package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.TaskService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.easyshell.server.service.classification.RuleModels.*;
import static com.easyshell.server.service.classification.RuleRepository.timestamp;

@Service
public class RuleShellService {
    private static final int TASK_TIMEOUT_SECONDS = 12;
    private static final int RUN_WINDOW_SECONDS = 35;
    private static final int MAX_OUTPUT_CHARS = 8192;
    private static final String SELECT_RUN = """
            SELECT r.id,r.agent_id AS host_agent,r.generation,r.script_hash,r.test_json,r.deadline_at,r.started_at,
                   r.task_id,a.task_id AS receipt_task,a.agent_id AS receipt_agent,
                   a.finished_at,a.result_status,a.result_exit_code,a.result_coverage,
                   CASE WHEN j.status=2 AND j.exit_code=0 AND j.finished_at IS NOT NULL
                             AND a.result_coverage='COMPLETE' AND CHAR_LENGTH(a.result_output)<=8192
                        THEN a.result_output END AS result_output,
                   t.script_content
            FROM cluster_rule_shell_run r
            LEFT JOIN task t ON t.id=r.task_id AND t.created_by=r.actor_id AND t.total_count=1
                AND t.script_type='shell' AND t.timeout_seconds=12
            LEFT JOIN task_target_snapshot s ON s.task_id=t.id AND s.completed=1 AND s.target_count=1
            LEFT JOIN task_target_snapshot_item i ON i.task_id=s.task_id AND i.agent_id=r.agent_id AND i.generation=r.generation
            LEFT JOIN job j ON j.task_id=i.task_id AND j.agent_id=i.agent_id AND j.target_generation=i.generation
                AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=j.task_id AND other.id<>j.id)
            LEFT JOIN job_send_attempt a ON a.job_id=j.id AND a.agent_id=r.agent_id AND a.task_id=t.id
                AND a.generation=r.generation AND a.state='RESULT'
                AND (a.auth_kind='BOUND' OR (a.auth_kind='LEGACY' AND j.bound_required=0))
            """;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final RuleRepository rules;
    private final TaskService tasks;
    private final HostAclService acl;
    private final AgentConnectionProbe connections;
    private final LiteUserAccess users;

    RuleShellService(JdbcTemplate jdbc, RuleRepository rules, TaskService tasks, HostAclService acl,
                     AgentConnectionProbe connections, LiteUserAccess users) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.rules = rules;
        this.tasks = tasks;
        this.acl = acl;
        this.connections = connections;
        this.users = users;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ShellTestResult test(long actor, ShellTest test) {
        users.requireActive(actor);
        if (test == null || !RuleEvaluator.validShell(test.shell()) || !validId(test.requestId())
                || test.agentId() == null || test.generation() <= 0) {
            throw new BusinessException(400, "Invalid Shell test");
        }
        var generations = jdbc.queryForList(
                "SELECT generation FROM host_identity WHERE agent_id=? AND active=1 FOR UPDATE", Long.class, test.agentId());
        if (!generations.equals(List.of(test.generation()))) throw staleHost();
        requireHost(actor, test.agentId(), test.generation());
        Run existing = testRun(actor, test.agentId(), test.requestId());
        if (existing != null) {
            if (!Objects.equals(existing.testJson(), rules.encode(test.shell())) || existing.generation() != test.generation()) {
                throw new BusinessException(409, "Shell test request changed");
            }
            return result(existing, test.shell(), Instant.now());
        }
        if (!canDispatch(test.agentId())) throw staleHost();
        Instant now = RuleRefreshQueue.now();
        if (!allowed(test.shell().script(), actor)) throw approvalRequired();
        start(test.requestId(), null, actor, test.agentId(), test.generation(), test.shell(), now,
                now.plusSeconds(RUN_WINDOW_SECONDS));
        return new ShellTestResult(test.requestId(), true, null, noResult());
    }

    @Transactional(readOnly = true)
    public ShellTestResult readTest(long actor, String agentId, String id) {
        users.requireActive(actor);
        Run run = validId(id) ? testRun(actor, agentId, id) : null;
        if (run == null) throw new BusinessException(404, "Shell test not found");
        requireHost(actor, agentId, run.generation());
        return result(run, rules.decode(run.testJson(), ShellCondition.class), Instant.now());
    }

    private void requireHost(long actor, String agentId, long generation) {
        if (acl.activeGeneration(actor, agentId).orElse(0) != generation) throw staleHost();
    }

    private Run testRun(long actor, String agentId, String id) {
        return query(SELECT_RUN + " WHERE r.id=? AND r.actor_id=? AND r.agent_id=? AND r.batch_id IS NULL",
                id, actor, agentId).stream().findFirst().orElse(null);
    }

    Map<String, Map<String, Run>> previewRuns(long actor, Set<ShellCondition> checks, Instant now) {
        if (checks.isEmpty()) return Map.of();
        var hashes = checks.stream().map(check -> hash(check.script())).distinct().toList();
        var result = new HashMap<String, Map<String, Run>>();
        named.query(SELECT_RUN + """
                JOIN host_identity h ON h.agent_id=r.agent_id AND h.active=1 AND h.generation=r.generation
                WHERE r.actor_id=:actor AND r.batch_id IS NULL AND r.script_hash IN (:hashes) AND r.started_at>=:since
                AND NOT EXISTS (SELECT 1 FROM cluster_rule_shell_run newer
                    WHERE newer.actor_id=r.actor_id AND newer.agent_id=r.agent_id AND newer.generation=r.generation
                    AND newer.batch_id IS NULL AND newer.script_hash=r.script_hash
                    AND (newer.started_at>r.started_at OR (newer.started_at=r.started_at AND newer.id>r.id)))
                """, Map.of("actor", actor, "hashes", hashes, "since", timestamp(now.minusSeconds(900))), rs -> {
            Run run = mapRun(rs, 0);
            result.computeIfAbsent(rs.getString("host_agent"), ignored -> new HashMap<>()).put(run.hash(), run);
        });
        return result;
    }

    Map<String, Run> batchRuns(Batch batch, String agentId, long generation) {
        var result = new HashMap<String, Run>();
        for (Run run : query(SELECT_RUN + " WHERE r.batch_id=? AND r.actor_id=? AND r.agent_id=? AND r.generation=?",
                batch.id(), batch.executorId(), agentId, generation)) {
            result.put(run.hash(), run);
        }
        return result;
    }

    void startMissing(Batch batch, Target target, Set<ShellCondition> checks, Map<String, Run> runs, Instant now) {
        for (ShellCondition check : checks) {
            if (runs.containsKey(hash(check.script())) || !allowed(check.script(), batch.executorId())) continue;
            var until = now.plusSeconds(RUN_WINDOW_SECONDS);
            if (until.isAfter(batch.deadlineAt())) until = batch.deadlineAt();
            Run run = start(UUID.randomUUID().toString(), batch.id(), batch.executorId(), target.agentId(),
                    target.generation(), check, now, until);
            runs.put(run.hash(), run);
        }
    }

    /** Called after locking the host identity; retirement may also change the agent row. */
    boolean canDispatch(String agentId) {
        return connections.isConnected(agentId) && jdbc.query(
                "SELECT lifecycle_state FROM agent WHERE id=? FOR UPDATE NOWAIT",
                (rs, row) -> !"DELETING".equals(rs.getString(1)), agentId).equals(List.of(true));
    }

    private Run start(String id, Long batchId, long actor, String agentId, long generation, ShellCondition check,
                      Instant now, Instant deadline) {
        // Use the ordinary gate, with the exact reviewed bytes and no approval exemption.
        var task = tasks.createAndDispatch(taskRequest(check.script(), agentId), actor);
        String hash = hash(check.script());
        String test = batchId == null ? rules.encode(check) : null;
        jdbc.update("""
                INSERT INTO cluster_rule_shell_run
                    (id,batch_id,actor_id,agent_id,generation,script_hash,task_id,test_json,started_at,deadline_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, id, batchId, actor, agentId, generation, hash, task.getId(), test, timestamp(now), timestamp(deadline));
        return new Run(id, generation, hash, test, deadline, now, null, null, null, null, null, check.script());
    }

    void validateScripts(Set<ShellCondition> checks, long actor) {
        for (ShellCondition check : checks) {
            if (!allowed(check.script(), actor)) throw approvalRequired();
        }
    }

    private boolean allowed(String script, long actor) {
        var risk = tasks.prepare(taskRequest(script, null), actor).riskAssessment();
        return risk != null && risk.getOverallRisk() == RiskLevel.LOW;
    }

    private static TaskCreateRequest taskRequest(String script, String agentId) {
        var request = new TaskCreateRequest();
        request.setName("Cluster Shell condition");
        request.setScriptContent(script);
        request.setScriptType("shell");
        request.setTimeoutSeconds(TASK_TIMEOUT_SECONDS);
        if (agentId != null) request.setAgentIds(List.of(agentId));
        return request;
    }

    static Evidence evidence(ShellCondition check, Map<String, Run> runs, Instant now) {
        return result(runs.get(hash(check.script())), check, now).evidence();
    }

    static ShellTestResult result(Run run, ShellCondition check, Instant now) {
        if (run == null) return new ShellTestResult(null, false, null, noResult());
        if (run.received() == null && now.isBefore(run.deadline())) {
            return new ShellTestResult(run.id(), true, null, noResult());
        }
        String output = run.output();
        if (!check.script().equals(run.script()) || run.received() == null || run.received().isBefore(run.started())
                || run.received().isAfter(run.deadline()) || run.received().isAfter(now)
                || !Integer.valueOf(2).equals(run.status()) || !Integer.valueOf(0).equals(run.exit())) {
            return new ShellTestResult(run.id(), false, null, new Evidence(Decision.UNKNOWN, "SHELL_FAILED", "SHELL", null));
        }
        if (!"COMPLETE".equals(run.coverage()) || output == null || output.length() > MAX_OUTPUT_CHARS) {
            return new ShellTestResult(run.id(), false, null,
                    new Evidence(Decision.UNKNOWN, "SHELL_OUTPUT_UNAVAILABLE", "SHELL", run.received()));
        }
        String value = output.strip();
        boolean match = switch (check.comparison()) {
            case EQUALS -> value.equals(check.expected());
            case NOT_EQUALS -> !value.equals(check.expected());
            case CONTAINS -> value.contains(check.expected());
            case NOT_CONTAINS -> !value.contains(check.expected());
        };
        return new ShellTestResult(run.id(), false, output,
                new Evidence(match ? Decision.MATCH : Decision.MISS, match ? "SHELL_MATCH" : "SHELL_MISS", "SHELL", run.received()));
    }

    static Evidence noResult() {
        return new Evidence(Decision.UNKNOWN, "SHELL_NO_RESULT", "SHELL", null);
    }

    private List<Run> query(String query, Object... args) {
        return jdbc.query(query, RuleShellService::mapRun, args);
    }

    private static Run mapRun(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        var received = rs.getTimestamp("finished_at");
        // The database collation may consider distinct identity strings equal.
        boolean sameTarget = rs.getString("task_id").equals(rs.getString("receipt_task"))
                && rs.getString("host_agent").equals(rs.getString("receipt_agent"));
        return new Run(rs.getString("id"), rs.getLong("generation"), rs.getString("script_hash"),
                rs.getString("test_json"), rs.getTimestamp("deadline_at").toInstant(),
                rs.getTimestamp("started_at").toInstant(), received == null ? null : received.toInstant(),
                rs.getObject("result_status", Integer.class), rs.getObject("result_exit_code", Integer.class),
                rs.getString("result_coverage"), sameTarget ? rs.getString("result_output") : null,
                rs.getString("script_content"));
    }

    static boolean validId(String id) {
        return id != null && id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    private static String hash(String script) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(script.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static BusinessException staleHost() {
        return new BusinessException(409, "SHELL_HOST_UNAVAILABLE", "The selected host is offline or its identity changed");
    }

    private static BusinessException approvalRequired() {
        return new BusinessException(449, "SHELL_APPROVAL_REQUIRED", "Only Shell commands allowed for unattended tasks can be used");
    }

    record Run(String id, long generation, String hash, String testJson, Instant deadline, Instant started,
               Instant received, Integer status, Integer exit, String coverage, String output, String script) {}
}
