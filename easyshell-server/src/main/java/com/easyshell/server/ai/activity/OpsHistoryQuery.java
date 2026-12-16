package com.easyshell.server.ai.activity;

import com.easyshell.server.common.time.StorageTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

import static com.easyshell.server.ai.activity.SiteQuery.Basis.*;

/** One row per incident before pagination; no chat, rule or delivery joins determine the population. */
@Component
public class OpsHistoryQuery implements SiteRecordReader {
    static final String START = """
             LEFT JOIN ai_ops_start s ON s.incident_id=i.id AND s.plan_id=i.plan_id
                 AND s.session_id=i.session_id AND s.actor_id=i.actor_id
            """;
    private static final String ATTEMPTS = """
             LEFT JOIN ai_ops_repair_attempt a ON a.incident_id=i.id AND a.plan_id=i.plan_id
                 AND a.session_id=i.session_id AND a.actor_id=i.actor_id
                 AND a.agent_id=i.agent_id AND a.generation=i.generation
            """;
    private static final String TASKS = " LEFT JOIN task t ON t.id=a.dispatched_task_id AND t.source='ai_ops' ";
    private static final String RESULTS = ATTEMPTS + TASKS + """
             LEFT JOIN ai_ops_repair_experience v ON v.verified_attempt_id=a.id AND v.origin_attempt_id=a.id
                 AND v.scope_kind='HOST' AND a.state='VERIFIED'
            """;
    static final String REPAIRS = RESULTS + """
             LEFT JOIN dispatch_confirmation c ON c.pending_task_id=a.pending_task_id
                 AND c.source='ai_ops' AND c.submitted_by=a.actor_id
             LEFT JOIN job j ON j.task_id=t.id AND j.agent_id=a.agent_id AND j.target_generation=a.generation
                 AND (j.id=a.job_id OR (a.job_id IS NULL AND NOT EXISTS (
                    SELECT 1 FROM job duplicate_job WHERE duplicate_job.task_id=j.task_id AND duplicate_job.id<>j.id
                      AND duplicate_job.agent_id=j.agent_id AND duplicate_job.target_generation=j.target_generation)))
             LEFT JOIN job_send_attempt d ON d.job_id=j.id AND d.task_id=j.task_id
                 AND d.agent_id=j.agent_id AND d.generation=j.target_generation
            """;
    private static final String RECEIPT = "COALESCE(d.finished_at,a.receipt_at)";
    private static final String OPEN = "(i.status='FIRING' AND i.recovered_at IS NULL)";
    private static final String UNKNOWN_END = "(i.recovered_at IS NULL AND i.status<>'FIRING')";
    private static final String UNDATED_RECOVERY = "i.recovered_at IS NULL AND i.status='RECOVERED'";
    private static final String AFFECTED = "(i.recovered_at>:lo OR " + OPEN + " OR (i.started_at>=:lo AND " + UNKNOWN_END + "))";
    private static final String ACTIVITY = activityTime();
    static final List<String> INVESTIGATIONS = List.of("PENDING", "STARTING", "RUNNING", "WAITING", "COMPLETED",
            "FAILED", "INTERRUPTED", "CANCELLED");
    static final List<String> STATES = List.of("PROPOSED", "PENDING", "DISPATCHED", "VERIFYING", "VERIFIED", "FAILED",
            "NOT_VERIFIED", "REJECTED", "EXPIRED", "UNKNOWN");
    static final Set<String> INCIDENTS = Set.of("FIRING", "RECOVERED", "RETIRED");
    private final NamedParameterJdbcTemplate sql;
    private final OpsEvidence evidence;

    OpsHistoryQuery(JdbcTemplate jdbc, OpsEvidence evidence) {
        this.sql = new NamedParameterJdbcTemplate(jdbc);
        this.evidence = evidence;
    }

    @Override public String domain() { return "OPS_INCIDENT"; }
    @Override public String prefix() { return "ops"; }

    @Override
    public Domain description() {
        return new Domain(domain(), prefix(), List.of("STARTED_IN_PERIOD", "ACTIVITY_IN_PERIOD", "AFFECTED_IN_PERIOD"),
                List.of("generation", "host", "operatorId", "planId", "probeId", "status"), INCIDENTS.stream().sorted().toList());
    }

    @Override
    public Map<String, Object> read(SiteReadContext context, String id) {
        return evidence.read(context, id);
    }

    @Override
    public Map<String, String> visibleTitles(SiteReadContext context, Set<String> ids) {
        var titles = new LinkedHashMap<String, String>();
        summaries(context, ids).forEach((id, item) -> titles.put(id, (String) item.get("title")));
        return titles;
    }

    @Override
    public Map<String, Map<String, Object>> summaries(SiteReadContext context, Set<String> ids) {
        var keys = new ArrayList<Long>();
        for (String id : ids) {
            if (!id.matches("[1-9][0-9]{0,18}")) continue;
            try {
                keys.add(Long.parseLong(id));
            } catch (NumberFormatException overflow) {
                // A malformed reference must not make the other slots unavailable.
            }
        }
        if (keys.isEmpty()) return Map.of();
        var rows = new LinkedHashMap<String, Map<String, Object>>();
        sql.query("SELECT " + OpsEvidence.SUMMARY + " FROM ai_ops_incident i " + START + OpsEvidence.NAMES
                + " WHERE i.id IN (:ids)", Map.of("ids", keys), rs -> {
            rows.put(rs.getString("id"), evidence.summary(rs));
        });
        return rows;
    }

    @Override
    public List<Host> resolveHost(SiteReadContext context, SiteQuery query) {
        var params = Map.of("host", query.host());
        var identifiers = sql.queryForList("""
                SELECT agent_id FROM host_identity WHERE agent_id=:host
                UNION ALL SELECT agent_id FROM ai_ops_incident WHERE agent_id=:host LIMIT 1
                """, params, String.class);
        if (!identifiers.isEmpty()) return List.of(new Host(evidence.hostId(identifiers.get(0)), query.generation()));
        return sql.query("""
                SELECT h.agent_id,h.generation FROM host_identity h JOIN agent a ON a.id=h.agent_id
                 WHERE h.active=1 AND a.hostname=:host
                """ + (query.generation() == null ? "" : " AND h.generation=:generation")
                + " ORDER BY h.agent_id LIMIT 10", new MapSqlParameterSource(params).addValue("generation", query.generation()),
                (rs, n) -> new Host(evidence.hostId(rs.getString(1)), rs.getLong(2)));
    }

    @Override
    public Page search(SiteReadContext context, SiteQuery query, SiteQuery.Window window, Position after) {
        var params = new MapSqlParameterSource()
                .addValue("lo", StorageTime.encode(window.from()))
                .addValue("hi", StorageTime.encode(window.toExclusive()))
                .addValue("asOf", StorageTime.encode(context.asOf()));
        String scope = scope(query, params);
        String cohort = switch (query.basis()) {
            case CURRENT -> throw SiteQuery.invalid("BASIS");
            case STARTED_IN_PERIOD -> "SELECT i.id,i.started_at event_at FROM ai_ops_incident i " + scope
                    + " AND i.started_at>=:lo";
            case AFFECTED_IN_PERIOD -> "SELECT i.id,i.started_at event_at FROM ai_ops_incident i " + scope
                    + " AND " + AFFECTED;
            case ACTIVITY_IN_PERIOD -> "SELECT i.id,MAX(" + ACTIVITY + ") event_at FROM ai_ops_incident i "
                    + START + REPAIRS + scope + " GROUP BY i.id HAVING MAX(" + ACTIVITY + ")>=:lo";
        };
        String selected = " FROM (" + cohort + ") selected JOIN ai_ops_incident i ON i.id=selected.id " + START;
        var missing = new LinkedHashMap<String, String>();
        var counts = counts(query, selected, params);
        if (counts.get("undatedRecoveriesAmongStarted") > 0) {
            partial(counts, missing, "recoveredInPeriodAmongStarted", "RECOVERY_TIME_NOT_RECORDED");
        }
        if (query.basis() == AFFECTED_IN_PERIOD) {
            affected(scope, params, counts, missing, window.toExclusive().isAfter(context.asOf()));
        }
        if (query.basis() == ACTIVITY_IN_PERIOD) {
            activityGaps(scope, params, counts, missing);
        }
        if (after != null) {
            params.addValue("time", StorageTime.encode(after.time())).addValue("last", Long.parseLong(after.id()));
        }
        params.addValue("limit", query.limit() + 1);
        var items = sql.query("SELECT selected.event_at," + OpsEvidence.SUMMARY + selected + OpsEvidence.NAMES
                + (after == null ? "" : " WHERE selected.event_at<:time OR (selected.event_at=:time AND i.id<:last)")
                + " ORDER BY selected.event_at DESC,i.id DESC LIMIT :limit", params, (rs, n) -> {
            var item = evidence.summary(rs);
            var event = StorageTime.instant(rs.getObject("event_at", LocalDateTime.class));
            item.put("eventAt", event.toString());
            return new Row(item, new Position(event, rs.getString("id")));
        });
        Position next = items.size() > query.limit() ? items.get(query.limit() - 1).position : null;
        var displayed = items.stream().limit(query.limit()).toList();
        summarizeAttempts(displayed, counts.get("linkedRepairAttemptsAsOf"));
        return new Page(counts, displayed.stream().map(Row::item).toList(), next, missing);
    }

    private record Row(Map<String, Object> item, Position position) {}

    private void summarizeAttempts(List<Row> rows, long total) {
        if (rows.isEmpty()) return;
        var byId = new LinkedHashMap<Long, Map<String, Object>>();
        for (var row : rows) {
            byId.put(Long.parseLong(row.position.id()), row.item);
            row.item.put("repairAttempts", 0L);
            row.item.put("verifiedAttempts", 0L);
        }
        if (total == 0) return;
        sql.query("""
                SELECT i.id,COUNT(a.id),COUNT(CASE WHEN a.state='VERIFIED' THEN a.id END)
                 FROM ai_ops_incident i
                """ + ATTEMPTS + " WHERE i.id IN (:ids) GROUP BY i.id", Map.of("ids", byId.keySet()), rs -> {
            var item = byId.get(rs.getLong(1));
            item.put("repairAttempts", rs.getLong(2));
            item.put("verifiedAttempts", rs.getLong(3));
        });
    }

    private String scope(SiteQuery query, MapSqlParameterSource params) {
        String where = " WHERE i.started_at<:hi AND i.started_at<=:asOf";
        if (query.operatorId() != null) {
            params.addValue("actor", query.operatorId());
            where += " AND i.actor_id=:actor";
        }
        if (query.planId() != null) {
            params.addValue("plan", query.planId());
            where += " AND i.plan_id=:plan";
        }
        if (query.probeId() != null) {
            params.addValue("probe", query.probeId());
            where += " AND i.probe_id=:probe";
        }
        if (query.status() != null) {
            if (!INCIDENTS.contains(query.status())) throw SiteQuery.invalid("STATUS");
            params.addValue("status", query.status());
            where += " AND i.status=:status";
        }
        if (query.host() != null) {
            params.addValue("host", query.host());
            where += " AND i.agent_id=:host";
            if (query.generation() != null) {
                params.addValue("generation", query.generation());
                where += " AND i.generation=:generation";
            }
        }
        return where;
    }

    private Map<String, Long> counts(SiteQuery query, String selected, MapSqlParameterSource params) {
        var metrics = new Metrics();
        metrics.count("total", "i.id");
        metrics.count("started", "i.id", "i.started_at>=:lo");
        metrics.count("recoveredInPeriodAmongStarted", "i.id", "i.started_at>=:lo AND " + during("i.recovered_at"));
        metrics.count("undatedRecoveriesAmongStarted", "i.id", "i.started_at>=:lo AND " + UNDATED_RECOVERY);
        metrics.count("recoveredAsOf", "i.id", "i.status='RECOVERED'");
        metrics.count("openAsOf", "i.id", OPEN);
        metrics.count("retiredAsOf", "i.id", "i.status='RETIRED'");
        metrics.count("initialInvestigationsAsOf", "s.incident_id");
        metrics.count("initialRunsAdmittedAsOf", "s.incident_id", "s.run_id IS NOT NULL");
        metrics.count("initialInvestigationNotRecordedAsOf", "i.id", "s.incident_id IS NULL");
        for (var status : INVESTIGATIONS) {
            metrics.count("initialInvestigation" + camel(status) + "AsOf", "i.id", "s.status='" + status + "'");
        }
        metrics.count("linkedRepairAttemptsAsOf", "a.id");
        metrics.count("linkedTasksAsOf", "t.id");
        metrics.count("verifiedIncidentsAsOf", "i.id", "a.state='VERIFIED'");
        metrics.count("verifiedAttemptsAsOf", "a.id", "a.state='VERIFIED'");
        if (query.basis() == ACTIVITY_IN_PERIOD) {
            metrics.count("recoveredInPeriod", "i.id", during("i.recovered_at"));
            metrics.count("investigationsQueuedInPeriod", "s.incident_id", during("s.created_at"));
            metrics.count("repairAttemptsInPeriod", "a.id", during("a.created_at"));
            for (var state : STATES) {
                metrics.count("attemptsCreatedInPeriod" + camel(state) + "AsOf", "a.id",
                        during("a.created_at") + " AND a.state='" + state + "'");
            }
            metrics.count("decisionsInPeriod", "c.id", during("c.decided_at"));
            metrics.count("tasksInPeriod", "t.id", during("t.started_at"));
            metrics.count("sendAttemptsInPeriod", "d.job_id", during("d.started_at"));
            metrics.count("receiptsInPeriod", "a.id", during(RECEIPT));
            metrics.count("successfulReceiptsInPeriod", "a.id", during("d.finished_at")
                    + " AND d.state='RESULT' AND j.status=2 AND d.result_status=2 AND d.result_exit_code=0");
            metrics.count("verificationsPassedInPeriod", "a.id", during("v.created_at"));
            metrics.count("verifiedIncidentsInPeriod", "i.id", during("v.created_at"));
        }
        return metrics.fetch(selected + (query.basis() == ACTIVITY_IN_PERIOD ? REPAIRS : ATTEMPTS + TASKS), params);
    }

    private void activityGaps(String scope, MapSqlParameterSource params, Map<String, Long> counts,
                              Map<String, String> missing) {
        // An older incident can have no dated event in the window. Never substitute checked_at,
        // receipt_at or a later promotion for the first host verification.
        var gaps = new Metrics();
        gaps.count("undatedVerification", "a.id", "a.created_at<:hi AND a.state='VERIFIED' AND v.id IS NULL");
        gaps.count("undatedTask", "a.id", "a.created_at<:hi AND a.dispatched_task_id IS NOT NULL AND t.started_at IS NULL");
        gaps.count("undatedRecovery", "i.id", UNDATED_RECOVERY);
        var unknown = gaps.fetch(" FROM ai_ops_incident i " + RESULTS + scope, params);
        if (unknown.get("undatedVerification") > 0) {
            partial(counts, missing, "verificationsPassedInPeriod", "VERIFICATION_TIME_NOT_RECORDED");
            partial(counts, missing, "verifiedIncidentsInPeriod", "VERIFICATION_TIME_NOT_RECORDED");
        }
        if (unknown.get("undatedTask") > 0) partial(counts, missing, "tasksInPeriod", "TASK_TIME_NOT_RECORDED");
        if (unknown.get("undatedRecovery") > 0) partial(counts, missing, "recoveredInPeriod", "RECOVERY_TIME_NOT_RECORDED");
    }

    private void affected(String scope, MapSqlParameterSource params, Map<String, Long> counts,
                          Map<String, String> missing, boolean ongoing) {
        // Recovery exactly at lo is an event, but has zero overlap. At hi the incident
        // was still open immediately before the boundary. Retirement has no timestamp.
        var metrics = new Metrics();
        metrics.count("recoveredInPeriod", "i.id", during("i.recovered_at"));
        metrics.count("undatedRecoveries", "i.id", UNDATED_RECOVERY);
        metrics.count("affectedInPeriod", "i.id", AFFECTED);
        metrics.count("crossDayAffected", "i.id", "i.started_at<:lo AND " + AFFECTED);
        metrics.count("openAtPeriodEnd", "i.id", "i.recovered_at>=:hi OR " + OPEN);
        metrics.count("unknownOverlap", "i.id", "i.started_at<:lo AND " + UNKNOWN_END);
        metrics.count("unknownAtPeriodEnd", "i.id", UNKNOWN_END);
        counts.putAll(metrics.fetch(" FROM ai_ops_incident i " + scope, params));
        if (counts.get("undatedRecoveries") > 0) {
            partial(counts, missing, "recoveredInPeriod", "RECOVERY_TIME_NOT_RECORDED");
        }
        if (counts.get("unknownOverlap") > 0) {
            partial(counts, missing, "affectedInPeriod", "END_TIME_NOT_RECORDED");
            partial(counts, missing, "crossDayAffected", "END_TIME_NOT_RECORDED");
        }
        if (ongoing) {
            counts.put("openAtPeriodEnd", null);
            counts.remove("unknownAtPeriodEnd");
            missing.put("openAtPeriodEnd", "PERIOD_NOT_ENDED");
        } else if (counts.get("unknownAtPeriodEnd") > 0) {
            partial(counts, missing, "openAtPeriodEnd", "END_TIME_NOT_RECORDED");
        }
    }

    private static void partial(Map<String, Long> counts, Map<String, String> missing, String metric, String reason) {
        counts.put(metric + "AtLeast", counts.put(metric, null));
        missing.put(metric, reason);
    }

    private static String camel(String value) {
        var result = new StringBuilder();
        for (String word : value.split("_")) result.append(word.charAt(0)).append(word.substring(1).toLowerCase(java.util.Locale.ROOT));
        return result.toString();
    }

    private static String during(String time) {
        return "(" + time + ">=:lo AND " + time + "<:hi AND " + time + "<=:asOf)";
    }

    private static String activityTime() {
        var latest = new StringJoiner(",", "GREATEST(i.started_at,", ")");
        for (String time : List.of("i.recovered_at", "s.created_at", "a.created_at", "c.decided_at", "t.started_at",
                "d.started_at", RECEIPT, "v.created_at")) {
            latest.add("CASE WHEN " + during(time) + " THEN " + time + " ELSE i.started_at END");
        }
        return latest.toString();
    }

    /** All expressions and keys are constants owned by this domain. Request values are bound separately. */
    private final class Metrics {
        private final Map<String, String> fields = new LinkedHashMap<>();

        void count(String name, String key) { fields.put(name, "COUNT(DISTINCT " + key + ")"); }
        void count(String name, String key, String condition) {
            count(name, "CASE WHEN " + condition + " THEN " + key + " END");
        }

        Map<String, Long> fetch(String from, MapSqlParameterSource params) {
            return sql.queryForObject("SELECT " + String.join(",", fields.values()) + from, params, (rs, n) -> {
                var result = new LinkedHashMap<String, Long>();
                int index = 1;
                for (String name : fields.keySet()) result.put(name, rs.getLong(index++));
                return result;
            });
        }
    }
}
