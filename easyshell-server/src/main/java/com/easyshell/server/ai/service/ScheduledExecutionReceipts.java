package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/** One committed view of the immutable target set, jobs and send attempts. Never locks a Job. */
final class ScheduledExecutionReceipts {
    private static final int MAX_TARGETS = 50;
    private static final int OUTPUT_BUDGET = 1_000_000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final SensitiveDataFilter filter;

    ScheduledExecutionReceipts(JdbcTemplate jdbc, SensitiveDataFilter filter) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.filter = filter;
    }

    enum Outcome { RUNNING, UNKNOWN, FAILED, SUCCESS }

    Map<String, Execution> read(Collection<String> tasks) {
        var executions = new HashMap<String, Execution>();
        if (tasks.isEmpty()) return executions;
        // Do not fetch script content, live logs or per-host result blobs while polling.
        named.query("""
                SELECT t.id,t.source,t.created_by,t.total_count,s.completed,s.target_count,
                       j.task_id,j.agent_id,j.target_generation,j.status,j.exit_code,j.started_at,
                       i.agent_id AS expected_agent,i.generation AS expected_generation,
                       a.state,a.result_status,a.result_exit_code,a.lease_until<=CURRENT_TIMESTAMP(6) AS overdue,
                       CASE WHEN a.job_id IS NULL OR (a.task_id=j.task_id AND a.agent_id=j.agent_id
                         AND a.generation=j.target_generation AND (j.bound_required=FALSE OR a.auth_kind='BOUND'))
                         THEN TRUE ELSE FALSE END AS exact_attempt,
                       TIMESTAMPADD(SECOND,t.timeout_seconds+60,t.created_at)<=CURRENT_TIMESTAMP(6) AS old_task
                FROM task t
                LEFT JOIN task_target_snapshot s ON s.task_id=t.id
                LEFT JOIN job j ON j.task_id=t.id
                LEFT JOIN task_target_snapshot_item i ON i.task_id=t.id AND i.agent_id=j.agent_id
                LEFT JOIN job_send_attempt a ON a.job_id=j.id
                WHERE t.id IN (:tasks) AND t.total_count BETWEEN 1 AND :max
                  AND t.total_count=(SELECT COUNT(*) FROM job all_jobs WHERE all_jobs.task_id=t.id)
                """, Map.of("tasks", tasks, "max", MAX_TARGETS), rs -> {
            String id = rs.getString("id");
            var execution = executions.get(id);
            if (execution == null) {
                execution = new Execution(rs);
                executions.put(id, execution);
            }
            execution.accept(rs);
        });
        return executions;
    }

    static final class Execution {
        private final Set<String> agents = new HashSet<>();
        private final String task;
        private final Long actor;
        private final String source;
        private final int total;
        private final boolean old;
        private boolean unknown;
        private boolean queued;
        private boolean running;
        private boolean failed;

        Execution(ResultSet rs) throws SQLException {
            task = rs.getString("id");
            actor = rs.getObject("created_by", Long.class);
            source = rs.getString("source");
            total = rs.getInt("total_count");
            old = rs.getBoolean("old_task");
            unknown = !rs.getBoolean("completed") || total != rs.getInt("target_count");
        }

        private void accept(ResultSet rs) throws SQLException {
            String agent = rs.getString("agent_id");
            long generation = rs.getLong("target_generation");
            if (!task.equals(rs.getString("task_id")) || agent == null || !agents.add(agent)
                    || !agent.equals(rs.getString("expected_agent")) || generation <= 0
                    || generation != rs.getLong("expected_generation") || !rs.getBoolean("exact_attempt")) {
                unknown = true;
                return;
            }
            String attempt = rs.getString("state");
            int status = rs.getInt("status");
            Integer exit = rs.getObject("exit_code", Integer.class);
            if (attempt == null && rs.getTimestamp("started_at") == null) {
                // A generation-bound terminal Job cannot gain a send attempt after local rejection.
                if (status == 0) queued = true;
                else if (status == 3 || status == 4 || status == 5) failed = true;
                else unknown = true;
            } else if ("SEND_STARTED".equals(attempt) && status == 1 && !rs.getBoolean("overdue")) {
                running = true;
            } else if ("RESULT".equals(attempt) && status == rs.getInt("result_status")
                    && Objects.equals(exit, rs.getObject("result_exit_code", Integer.class))) {
                if (status == 3 || status == 4) failed = true;
                else if (status != 2 || exit == null) unknown = true;
                else if (exit != 0) failed = true;
            } else {
                unknown = true;
            }
        }

        Outcome outcome(Long owner, boolean legacy, boolean confirmed) {
            // A held wave can outlive the first job's timeout. Only the wave owner may expire it.
            if (unknown || agents.size() != total || actor == null || !actor.equals(owner)
                    || (!"scheduled".equals(source) && !(legacy && !confirmed && "user".equals(source)))
                    || (legacy && queued && old)) {
                return Outcome.UNKNOWN;
            }
            if (queued || running) return Outcome.RUNNING;
            return failed ? Outcome.FAILED : Outcome.SUCCESS;
        }
    }

    record Output(String text, String coverage) {}

    /** Only invoked after every job has settled. Drop oversized values whole, before masking. */
    Output output(Execution execution) {
        record Line(String text, String coverage) {}
        var lines = jdbc.query("""
                SELECT CASE WHEN CHAR_LENGTH(body)<=? THEN body END,
                       CASE WHEN CHAR_LENGTH(body)>? THEN 'TRUNCATED' ELSE coverage END
                FROM (SELECT j.agent_id,CASE WHEN a.state='RESULT' THEN a.result_output ELSE j.output END AS body,
                             CASE WHEN a.state='RESULT' THEN a.result_coverage END AS coverage
                      FROM job j LEFT JOIN job_send_attempt a ON a.job_id=j.id WHERE j.task_id=?) results
                ORDER BY agent_id LIMIT ?
                """, (rs, n) -> new Line(rs.getString(1), rs.getString(2)), OUTPUT_BUDGET / execution.total,
                OUTPUT_BUDGET / execution.total, execution.task, execution.total + 1);
        if (lines.size() != execution.total) throw new IllegalStateException("Scheduled results changed");
        String coverage = "COMPLETE";
        if (lines.stream().anyMatch(line -> "TRUNCATED".equals(line.coverage()))) coverage = "TRUNCATED";
        else if (lines.stream().anyMatch(line -> !"COMPLETE".equals(line.coverage())
                || line.text() == null || line.text().isBlank())) coverage = "MISSING";
        var masked = lines.stream().map(line -> filter.evidence(line.text())).toList();
        if ("COMPLETE".equals(coverage) && masked.stream().anyMatch(value -> !value.retained())) coverage = "MISSING";
        var values = masked.stream().map(value -> Objects.toString(value.text(), "")).toList();
        try {
            // Separate capture boundaries prevent multiple JSON documents becoming an ambiguous single result.
            return new Output(values.size() == 1 ? values.get(0) : JSON.writeValueAsString(values), coverage);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException("Invalid inspection output", impossible);
        }
    }
}
