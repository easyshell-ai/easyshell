package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A released wave, a local job state and an actual send receipt are three different facts. */
final class ScheduleOutcomes {
    private static final int MAX_TARGETS = 50;
    private static final Set<String> SEND_STATES = Set.of("SEND_STARTED", "RESULT", "UNKNOWN");
    static final String SNAPSHOT = """
            s.completed=1 AND s.target_count>0
              AND s.target_count=(SELECT COUNT(*) FROM task_target_snapshot_item si WHERE si.task_id=s.task_id)
              AND NOT EXISTS (SELECT 1 FROM task_target_snapshot_item si
                              WHERE si.task_id=s.task_id AND (si.generation<=0 OR TRIM(si.agent_id)=''))
            """;
    private static final String OUTCOME = """
            j.status AS job_status, a.state AS send_state, a.result_status, a.result_exit_code, a.finished_at
            """;
    private static final String RECEIPT = """
            LEFT JOIN job_send_attempt a ON a.job_id=j.id AND a.task_id=j.task_id
              AND a.agent_id=j.agent_id AND a.generation=j.target_generation
            """;

    private ScheduleOutcomes() {}

    static String hostCondition(boolean generation) {
        return "EXISTS (SELECT 1 FROM task_target_snapshot_item i WHERE i.task_id=s.task_id AND i.agent_id=:host"
                + " AND CAST(i.agent_id AS BINARY(512))=CAST(:host AS BINARY(512))"
                + (generation ? " AND i.generation=:generation" : "") + ")";
    }

    static void principal(ResultSet row, Map<String, Object> item) throws SQLException {
        long id = row.getLong("principal_id");
        if (id > 0) {
            item.put("operatedBy", id);
            item.put("operatorRole", "EXECUTION_PRINCIPAL");
            item.put("executionPrincipal", id);
        }
    }

    static void report(NamedParameterJdbcTemplate sql, String task, int expected, Map<String, Object> item,
                       Map<String, String> missing) {
        var outcomes = sql.query("SELECT i.agent_id, i.generation, " + OUTCOME + """
                FROM task_target_snapshot_item i
                LEFT JOIN job j ON j.task_id=i.task_id AND j.agent_id=i.agent_id AND j.target_generation=i.generation
                """ + RECEIPT + """
                WHERE i.task_id=:task ORDER BY i.agent_id,j.id LIMIT :cap
                """, Map.of("task", task, "cap", MAX_TARGETS + 1), (row, n) -> outcome(row));
        include("outcomes", outcomes, expected, item, missing);
    }

    static void waves(NamedParameterJdbcTemplate sql, ResultSet journal, Integer expected, Map<String, Object> item,
                      Map<String, String> missing) throws SQLException {
        String occurrence = journal.getString("site_id");
        var waves = sql.query("SELECT w.wave_no, w.released, w.deadline, j.agent_id, j.target_generation AS generation, "
                + OUTCOME + """
                FROM ai_schedule_wave w
                JOIN ai_schedule_occurrence o ON o.id=w.occurrence_id AND o.task_id=w.task_id
                LEFT JOIN job j ON j.id=w.job_id AND j.task_id=w.task_id
                """ + RECEIPT + """
                WHERE w.occurrence_id=:occurrence ORDER BY w.wave_no,w.job_id LIMIT :cap
                """, Map.of("occurrence", occurrence, "cap", MAX_TARGETS + 1), (row, n) -> {
            var wave = outcome(row);
            wave.put("waveNo", row.getInt("wave_no"));
            wave.put("released", row.getBoolean("released"));
            wave.put("deadline", JdbcSiteReader.time(row, "deadline"));
            return wave;
        });
        include("waves", waves, expected, item, missing);
        if (!waves.isEmpty()) {
            item.put("currentWave", journal.getInt("current_wave"));
            item.put("halted", journal.getBoolean("halted"));
        }
        // Reservations are deleted on settlement; these are current counts, never a historical peak.
        item.put("currentReservations", sql.queryForObject("""
                SELECT COUNT(*) AS held,
                  COUNT(CASE WHEN resource_key IN ('global:1','global:2','global:3','global:4') THEN 1 END) AS slots,
                  COUNT(CASE WHEN resource_key LIKE 'host:%' THEN 1 END) AS hosts,
                  COUNT(CASE WHEN resource_key LIKE 'cluster:%' THEN 1 END) AS clusters,
                  COUNT(CASE WHEN resource_key LIKE 'tag:%' THEN 1 END) AS tags
                FROM ai_schedule_reservation WHERE occurrence_id=:occurrence
                """, Map.of("occurrence", occurrence), (row, n) -> Map.of("total", row.getLong("held"),
                "globalSlots", row.getLong("slots"), "hosts", row.getLong("hosts"),
                "clusters", row.getLong("clusters"), "tags", row.getLong("tags"))));
    }

    private static Map<String, Object> outcome(ResultSet row) throws SQLException {
        var item = new LinkedHashMap<String, Object>();
        String id = JdbcSiteReader.label(row.getString("agent_id"));
        if (id != null && id.matches("[A-Za-z0-9._-]{1,64}")) item.put("hostId", id);
        item.put("generation", row.getObject("generation", Long.class));
        Integer status = row.getObject("job_status", Integer.class);
        item.put("jobStatus", status == null ? "NOT_RECORDED" : switch (status) {
            case 0 -> "PENDING";
            case 1 -> "RUNNING";
            case 2 -> "SUCCEEDED";
            case 3 -> "FAILED";
            case 4 -> "TIMEOUT";
            case 5 -> "CANCELLED";
            default -> "UNKNOWN";
        });
        String state = row.getString("send_state");
        String receipt = "UNCONFIRMED";
        item.put("sendStatus", state == null ? "NOT_RECORDED" : JdbcSiteReader.code(state, SEND_STATES));
        if ("RESULT".equals(state) && row.getObject("finished_at") != null) {
            Integer exit = row.getObject("result_exit_code", Integer.class);
            receipt = switch (row.getInt("result_status")) {
                case 2 -> exit == null ? "UNCONFIRMED" : exit == 0 ? "SUCCEEDED" : "FAILED";
                case 3 -> "FAILED";
                case 4 -> "TIMEOUT";
                default -> "UNKNOWN";
            };
            item.put("receiptAt", JdbcSiteReader.time(row, "finished_at"));
        }
        item.put("receiptStatus", receipt);
        return item;
    }

    private static void include(String key, List<Map<String, Object>> rows, Integer expected,
                                Map<String, Object> item, Map<String, String> missing) {
        item.put(key, rows.stream().limit(MAX_TARGETS).toList());
        if (rows.size() > MAX_TARGETS) missing.put(key, "DETAIL_LIMIT");
        else if (expected != null && expected != rows.size()) missing.put(key, "TARGET_COUNT_MISMATCH");
        else if (rows.stream().anyMatch(r -> "NOT_RECORDED".equals(r.get("jobStatus")))) {
            missing.put(key, "JOB_NOT_RECORDED");
        }
        if (rows.stream().anyMatch(r -> r.get("generation") == null || r.get("hostId") == null)) {
            missing.put("targets", "TARGET_IDENTITY_NOT_RECORDED");
        }
        if (rows.stream().anyMatch(r -> "UNCONFIRMED".equals(r.get("receiptStatus")))) {
            missing.put("receipts", "RESULT_UNCONFIRMED");
        }
    }

    static void partial(Map<String, Object> item, Map<String, String> missing) {
        if (!missing.isEmpty()) {
            item.put("coverage", "PARTIAL");
            item.put("missing", missing);
        }
    }
}
