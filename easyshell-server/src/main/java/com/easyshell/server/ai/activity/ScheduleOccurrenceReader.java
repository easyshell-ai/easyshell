package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Count the journal at claim/record time, including skips, independently of the planned instant. */
@Component
final class ScheduleOccurrenceReader extends JdbcSiteReader {
    static final String DOMAIN = "SCHEDULE_OCCURRENCE";
    static final String PREFIX = "schedule_occurrence";
    private static final Set<String> STATES = Set.of("CLAIMED", "SENT", "WAITING", "COMPLETED", "FAILED",
            "UNKNOWN", "CANCELLED", "SKIPPED", "SKIPPED_OVERLAP", "PARTIAL", "WAITING_EXPIRED");
    private static final Set<String> STATUSES = Stream.concat(STATES.stream(),
            Stream.of("MISSED_SLOT", "SCHEDULE_TARGET_BUSY", "SCHEDULE_CAPACITY_EXHAUSTED"))
            .collect(Collectors.toUnmodifiableSet());
    private static final Set<String> SCAN_STATES = Set.of("PENDING", "RUNNING", "WAITING", "COMPLETED", "PARTIAL",
            "FAILED", "CANCELLED");
    private static final String MISSED = "o.state='SKIPPED' AND o.skip_reason='MISSED_SLOT'";
    private static final String BUSY = "o.state='FAILED' AND o.error='SCHEDULE_TARGET_BUSY'";
    private static final String FULL = "o.state='FAILED' AND o.error='SCHEDULE_CAPACITY_EXHAUSTED'";
    // The reason columns can also contain arbitrary exception text. Only compare to fixed codes in SQL.
    private static final String STATUS = "CASE WHEN " + MISSED + " THEN 'MISSED_SLOT' WHEN " + BUSY
            + " THEN 'SCHEDULE_TARGET_BUSY' WHEN " + FULL + " THEN 'SCHEDULE_CAPACITY_EXHAUSTED' ELSE o.state END";
    private static final String PRINCIPAL = "COALESCE(t.created_by,sc.actor_user_id)";
    private static final String FROM = """
            ai_schedule_occurrence o
            LEFT JOIN task t ON t.id=o.task_id AND t.source='scheduled' AND o.state NOT IN ('SKIPPED','SKIPPED_OVERLAP')
            LEFT JOIN task_target_snapshot s ON s.task_id=t.id AND
            """ + ScheduleOutcomes.SNAPSHOT + """
            LEFT JOIN ai_inspect_report r ON r.id=o.report_id AND r.scheduled_task_id=o.scheduled_task_id
              AND (r.created_at IS NULL OR r.created_at<=:asOf)
            LEFT JOIN host_security_scan sc ON sc.id=o.scan_id AND sc.scheduled_task_id=o.scheduled_task_id
              AND sc.occurrence_id=o.id AND sc.scan_type='SCHEDULED' AND o.state NOT IN ('SKIPPED','SKIPPED_OVERLAP')
            """;

    ScheduleOccurrenceReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, FROM, "o.id", "o.created_at", """
                o.scheduled_task_id, o.state AS journal_state, o.definition_version, o.planned_epoch, o.scheduled_for,
                o.current_wave, o.halted, s.target_count, r.id AS report_key, UPPER(r.status) AS report_status,
                sc.id AS scan_key, sc.status AS scan_status,
                CASE WHEN o.slot_key LIKE 'manual:%' OR o.slot_key LIKE 'security-manual:%' THEN 'MANUAL'
                     WHEN o.slot_key LIKE 'cron:%' OR o.slot_key LIKE 'slot:%' OR o.slot_key LIKE 'security:%'
                     THEN 'SCHEDULER' ELSE 'UNKNOWN' END AS trigger_kind,
                """ + STATUS + " AS outcome_status, " + PRINCIPAL + " AS principal_id");
    }

    @Override protected boolean textualId() { return true; }

    @Override protected String condition() { return "o.created_at<=:asOf"; }

    @Override protected Set<String> statuses() { return STATUSES; }

    @Override
    protected Map<String, String> filters() {
        return Map.of("planId", "o.scheduled_task_id", "operatorId", PRINCIPAL, "status", STATUS);
    }

    @Override
    protected String hostCondition(boolean generation) {
        // A skipped overlap may point to somebody else's active scan. Only its own admission can supply targets.
        return ScheduleOutcomes.hostCondition(generation)
                + " OR EXISTS (SELECT 1 FROM host_security_scan_target st WHERE st.scan_id=sc.id AND st.agent_id=:host"
                + " AND CAST(st.agent_id AS BINARY(512))=CAST(:host AS BINARY(512))"
                + (generation ? " AND st.generation=:generation" : "") + ")";
    }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*) AS total,
                    COUNT(CASE WHEN %s THEN 1 END) AS missed,
                    COUNT(CASE WHEN %s THEN 1 END) AS busy,
                    COUNT(CASE WHEN %s THEN 1 END) AS capacity,
                    COUNT(CASE WHEN o.state='SKIPPED_OVERLAP' THEN 1 END) AS overlaps_count,
                    COUNT(CASE WHEN o.state='PARTIAL' THEN 1 END) AS partial_count
                """.formatted(MISSED, BUSY, FULL) + scopedFrom, params, (row, n) -> Map.of(
                "total", row.getLong("total"), "missedSlots", row.getLong("missed"),
                "targetBusy", row.getLong("busy"), "capacityExhausted", row.getLong("capacity"),
                "skippedOverlap", row.getLong("overlaps_count"), "partial", row.getLong("partial_count")));
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long plan = row.getLong("scheduled_task_id");
        Long epoch = row.getObject("planned_epoch", Long.class);
        String scheduled = epoch == null ? time(row, "scheduled_for") : ScheduleReader.epoch(epoch);
        String state = code(row.getString("journal_state"), STATES);
        String trigger = row.getString("trigger_kind");
        item.put("title", "Schedule #" + plan + " · " + (scheduled == null ? item.get("startedAt") : scheduled));
        item.put("planId", plan);
        item.put("definitionVersion", row.getInt("definition_version"));
        item.put("scheduledFor", scheduled);
        item.put("triggerKind", trigger);
        item.put("state", state);
        item.put("status", code(row.getString("outcome_status"), STATUSES));
        ScheduleOutcomes.principal(row, item);
        Long report = row.getObject("report_key", Long.class);
        if (report != null) {
            item.put("reportRef", InspectReportReader.PREFIX + ":" + report);
            item.put("reportStatus", code(row.getString("report_status"), InspectReportReader.STATUSES));
        }
        Long scan = row.getObject("scan_key", Long.class);
        if (scan != null) {
            item.put("scanRef", "security_scan:" + scan);
            item.put("scanStatus", code(row.getString("scan_status"), SCAN_STATES));
        }
        if (!detail) return;
        var missing = new LinkedHashMap<String, String>();
        if (scheduled == null) missing.put("scheduledFor", "PLANNED_TIME_NOT_RECORDED");
        if (!item.containsKey("executionPrincipal")
                && Set.of("SENT", "COMPLETED", "PARTIAL", "WAITING", "UNKNOWN").contains(state)) {
            missing.put("executionPrincipal", "EXECUTION_BINDING_NOT_RECORDED");
        }
        if (epoch != null) {
            Integer expected = "WAITING".equals(state) || "CANCELLED".equals(state)
                    ? null : row.getObject("target_count", Integer.class);
            ScheduleOutcomes.waves(sql, row, expected, item, missing);
        }
        ScheduleOutcomes.partial(item, missing);
    }
}
