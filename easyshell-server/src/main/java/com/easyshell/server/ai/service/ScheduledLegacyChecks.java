package com.easyshell.server.ai.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Discover pre-cutover work in bounded keyset pages. Old writers are disabled at cutover. */
final class ScheduledLegacyChecks {
    private static final int PAGE = 64;
    private static final int DISCOVERY_BUDGET = 6;
    private static final Set<String> OPEN = Set.of("CLAIMED", "WAITING", "SENT", "UNKNOWN");
    private final JdbcTemplate jdbc;
    private String afterOccurrence = "";
    private long afterReport;
    private long lastOrphan;
    private volatile long reportCeiling = Long.MAX_VALUE;

    ScheduledLegacyChecks(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void indexOccurrences() {
        if (afterOccurrence == null) return;
        // Only one pass: after discovery, unsettled rows have their own indexed next_check_at.
        var ids = new ArrayList<String>();
        var page = jdbc.query("""
                SELECT id,slot_key,planned_epoch,state FROM ai_schedule_occurrence
                WHERE next_check_at IS NULL AND id>? ORDER BY id LIMIT ?
                """, (rs, n) -> {
            String slot = rs.getString("slot_key");
            String id = rs.getString("id");
            if (rs.getObject("planned_epoch") == null && OPEN.contains(rs.getString("state"))
                    && (slot.startsWith("slot:") || slot.startsWith("manual:"))) ids.add(id);
            return id;
        }, afterOccurrence, PAGE);
        boolean full = ids.size() >= DISCOVERY_BUDGET;
        if (!ids.isEmpty()) {
            // New work and retries share the due index. Do not fill it faster than it drains.
            new NamedParameterJdbcTemplate(jdbc).update("""
                    UPDATE ai_schedule_occurrence SET next_check_at=CURRENT_TIMESTAMP(6)
                    WHERE id IN (:ids) AND next_check_at IS NULL AND planned_epoch IS NULL
                      AND state IN ('CLAIMED','WAITING','SENT','UNKNOWN')
                    """, Map.of("ids", full ? ids.subList(0, DISCOVERY_BUDGET) : ids));
        }
        afterOccurrence = full ? ids.get(DISCOVERY_BUDGET - 1) : page.size() < PAGE ? null : page.get(page.size() - 1);
    }

    // Before cutover a report could commit separately from its occurrence. A failed report is
    // not sufficient: the old tracker counted job status 6 as a completed failure.
    private static final String UNLINKED = """
            r.scheduled_task_id IS NOT NULL AND (r.pending_task_id IS NOT NULL OR r.execution_task_id IS NOT NULL)
            AND NOT EXISTS (SELECT 1 FROM ai_schedule_occurrence o WHERE o.report_id=r.id)
            AND (r.status IN ('pending_confirmation','running','unknown') OR r.status IS NULL
              OR EXISTS (SELECT 1 FROM dispatch_confirmation c WHERE c.pending_task_id=r.pending_task_id
                         AND (c.status='pending' OR (c.dispatched_task_id IS NOT NULL AND r.execution_task_id IS NULL)))
              OR EXISTS (SELECT 1 FROM job j LEFT JOIN job_send_attempt a ON a.job_id=j.id
                         WHERE j.task_id=r.execution_task_id AND (j.status IN (0,1,6) OR a.state IN ('SEND_STARTED','UNKNOWN'))))
            """;

    boolean unlinkedBusy(long scheduleId) {
        long ceiling = reportCeiling;
        return ceiling > 0 && !jdbc.queryForList("SELECT r.id FROM ai_inspect_report r "
                + "WHERE r.scheduled_task_id=? AND r.id<=? AND " + UNLINKED + " LIMIT 1",
                Long.class, scheduleId, ceiling).isEmpty();
    }

    List<Long> unlinkedReports() {
        if (reportCeiling == 0) return List.of();
        var ids = new ArrayList<Long>();
        var page = jdbc.query("""
                SELECT r.id,CASE WHEN
                """ + UNLINKED + """
                THEN TRUE ELSE FALSE END AS unlinked
                FROM (SELECT id,scheduled_task_id,status,pending_task_id,execution_task_id
                      FROM ai_inspect_report WHERE id>? AND id<=? ORDER BY id LIMIT ?) r ORDER BY r.id
                """, (rs, n) -> {
            long id = rs.getLong("id");
            if (rs.getBoolean("unlinked")) ids.add(id);
            return id;
        }, afterReport, reportCeiling, PAGE);
        if (!ids.isEmpty()) lastOrphan = ids.get(ids.size() - 1);
        if (page.size() < PAGE) {
            // Stop scanning once there are no unresolved orphans. New reports are always bound.
            reportCeiling = lastOrphan;
            afterReport = lastOrphan = 0;
        } else {
            afterReport = page.get(page.size() - 1);
        }
        return ids;
    }
}
