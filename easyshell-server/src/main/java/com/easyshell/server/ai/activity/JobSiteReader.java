package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Job status is local. Only a matching terminal send ledger row is a remote receipt. */
@Component
final class JobSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "JOB";
    private static final String PREFIX = "job";
    private static final Set<String> STATUSES = Set.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED",
            "TIMEOUT", "CANCELLED", "UNKNOWN");
    private static final Set<String> SEND_STATES = Set.of("SEND_STARTED", "UNKNOWN", "RESULT");
    private static final String STATUS = """
            CASE j.status WHEN 0 THEN 'PENDING' WHEN 1 THEN 'RUNNING' WHEN 2 THEN 'SUCCEEDED'
              WHEN 3 THEN 'FAILED' WHEN 4 THEN 'TIMEOUT' WHEN 5 THEN 'CANCELLED' ELSE 'UNKNOWN' END
            """;
    static final String RECEIPTS = """
             LEFT JOIN job_send_attempt d ON d.job_id=j.id AND d.task_id=j.task_id
                        AND d.agent_id=j.agent_id AND d.generation=j.target_generation
             LEFT JOIN ai_schedule_wave w ON w.job_id=j.id AND w.task_id=j.task_id
            """;
    static final String RECEIPT_COLUMNS = STATUS + """
             AS job_status, j.finished_at AS job_finished_at, d.state AS send_state, d.started_at AS send_at,
             d.finished_at AS receipt_at, d.result_status, d.result_exit_code, w.wave_no, w.released
            """;
    private static final String RECEIVED = "d.state='RESULT' AND d.finished_at IS NOT NULL";

    JobSiteReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "job j LEFT JOIN task t ON t.id=j.task_id AND " + TaskEvidence.EXECUTION
                        + RECEIPTS, "j.id", "j.started_at", """
                t.id AS parent_id, t.created_by AS operator_id, UPPER(REPLACE(t.source,'-','_')) AS source_kind,
                j.agent_id, j.target_generation,
                """ + RECEIPT_COLUMNS);
    }

    @Override protected boolean textualId() { return true; }
    @Override protected Set<String> statuses() { return STATUSES; }

    @Override
    protected Map<String, String> filters() {
        return Map.of("status", STATUS, "operatorId", "t.created_by");
    }

    @Override
    protected String hostCondition(boolean generation) {
        return "j.agent_id=:host AND CAST(j.agent_id AS BINARY(512))=CAST(:host AS BINARY(512))"
                + (generation ? " AND j.target_generation=:generation" : "");
    }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*) AS total, COUNT(d.job_id) AS sends,
                       COUNT(CASE WHEN %s THEN 1 END) AS receipts,
                       COUNT(CASE WHEN %s AND d.result_status=2 AND d.result_exit_code=0 THEN 1 END) AS succeeded
                """.formatted(RECEIVED, RECEIVED) + scopedFrom, params, (rs, n) ->
                Map.of("total", rs.getLong("total"), "sendAttemptsAsOf", rs.getLong("sends"),
                        "receiptsAsOf", rs.getLong("receipts"), "successfulReceiptsAsOf", rs.getLong("succeeded")));
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        item.put("title", "Job #" + row.getString("site_id"));
        TaskEvidence.operator(row, item, "EXECUTION_PRINCIPAL");
        TaskEvidence.source(row, item);
        String parent = TaskEvidence.key(row.getString("parent_id"));
        if (parent != null) item.put("taskRef", "task:" + parent);
        item.put("hostId", TaskEvidence.key(row.getString("agent_id")));
        item.put("generation", row.getObject("target_generation", Long.class));
        receipt(row, item);
        if (!detail) return;
        var missing = new LinkedHashMap<String, String>();
        if (parent == null) missing.put("taskRef", "TASK_UNAVAILABLE");
        if (item.get("generation") == null) missing.put("generation", "TARGET_GENERATION_NOT_RECORDED");
        if (item.get("hostId") == null) missing.put("hostId", "TARGET_UNAVAILABLE");
        if ("UNCONFIRMED".equals(item.get("receiptStatus"))) missing.put("receipt", "RESULT_UNCONFIRMED");
        TaskEvidence.coverage(item, missing);
    }

    static void receipt(ResultSet row, Map<String, Object> item) throws SQLException {
        item.put("status", code(row.getString("job_status"), STATUSES));
        item.put("finishedAt", time(row, "job_finished_at"));
        if (row.getObject("wave_no") != null) {
            item.put("wave", row.getInt("wave_no"));
            item.put("waveReleased", row.getBoolean("released"));
        }
        String state = row.getString("send_state");
        item.put("sendStatus", state == null ? "NOT_RECORDED" : code(state, SEND_STATES));
        item.put("sendStartedAt", time(row, "send_at"));
        String result = "UNCONFIRMED";
        if ("RESULT".equals(state) && row.getObject("receipt_at") != null) {
            Integer exit = row.getObject("result_exit_code", Integer.class);
            item.put("receiptAt", time(row, "receipt_at"));
            item.put("receiptExitCode", exit);
            result = switch (row.getInt("result_status")) {
                case 2 -> Integer.valueOf(0).equals(exit) ? "SUCCEEDED" : "UNCONFIRMED";
                case 3 -> "FAILED";
                case 4 -> "TIMEOUT";
                default -> "UNCONFIRMED";
            };
        }
        item.put("receiptStatus", result);
    }
}
