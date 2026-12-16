package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/** Definitions are mutable and can be deleted. Only occurrences describe historical runs. */
@Component
final class ScheduleReader extends JdbcSiteReader {
    static final String DOMAIN = "SCHEDULE";
    static final String PREFIX = "schedule";
    static final Set<String> TASK_TYPES = Set.of("INSPECT", "DETECT", "SECURITY", "DISK", "DOCKER_HEALTH",
            "CUSTOM", "SECURITY_SCAN");
    private static final Set<String> TARGET_TYPES = Set.of("AGENT", "CLUSTER", "TAG");
    private static final String STATUS = "CASE WHEN s.enabled=TRUE THEN 'ENABLED' ELSE 'PAUSED' END";

    ScheduleReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "ai_scheduled_task s", "s.id", null, """
                s.enabled, s.definition_version, s.created_by, s.created_at, s.last_run_at, s.script_due_epoch,
                UPPER(s.task_type) AS task_kind, UPPER(s.target_type) AS target_kind,
                CASE WHEN s.execution_user_id IS NOT NULL AND
                    (s.created_by IS NULL OR s.execution_user_id<>s.created_by) THEN TRUE ELSE FALSE END AS review_required
                """);
    }

    @Override protected Set<String> statuses() { return Set.of("ENABLED", "PAUSED"); }

    // The creator is not necessarily the person who last changed or paused the definition.
    @Override protected Map<String, String> filters() { return Map.of("planId", "s.id", "status", STATUS); }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        boolean enabled = row.getBoolean("enabled");
        boolean review = row.getBoolean("review_required");
        String type = code(row.getString("task_kind"), TASK_TYPES);
        item.put("title", "Schedule #" + id);
        item.put("planId", id);
        item.put("status", enabled ? "ENABLED" : "PAUSED");
        item.put("taskType", type);
        item.put("targetType", code(row.getString("target_kind"), TARGET_TYPES));
        item.put("definitionVersion", row.getInt("definition_version"));
        item.put("creatorReviewRequired", review);
        item.put("createdBy", row.getObject("created_by", Long.class));
        item.put("lastRunAt", time(row, "last_run_at"));
        if (detail) item.put("createdAt", time(row, "created_at"));
        if (enabled && !review) {
            // Only scripts have a persistent cursor. Do not extrapolate a scan from today's calendar.
            String due = "SECURITY_SCAN".equals(type) ? null : epoch(row.getObject("script_due_epoch", Long.class));
            if (due != null) item.put("nextRunAt", due);
            else if (detail) ScheduleOutcomes.partial(item, Map.of("nextRunAt", "CURSOR_NOT_RECORDED"));
        }
    }

    static String epoch(Long seconds) {
        if (seconds == null) return null;
        try {
            return Instant.ofEpochSecond(seconds).toString();
        } catch (DateTimeException invalid) {
            return null;
        }
    }
}
