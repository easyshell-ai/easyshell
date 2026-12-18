package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptVersionVO;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** One immutable submission binding and at most one saved version per generation. */
@Service
public class FindingGenerations {
    private static final String LIVE_HOST = """
            JOIN host_identity i ON i.agent_id=f.agent_id AND i.generation=f.generation AND i.active=1
                AND CAST(i.agent_id AS BINARY(256))=CAST(f.agent_id AS BINARY(256))
            JOIN agent h ON h.id=i.agent_id AND (h.lifecycle_state IS NULL OR h.lifecycle_state<>'DELETING')
                AND CAST(h.id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))
            """;
    private final JdbcTemplate jdbc;

    public FindingGenerations(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public enum Status { RUNNING, WAITING_INPUT, COMPLETED, FAILED, CANCELLED, UNKNOWN }
    public record Receipt(long id, long findingId, HostSecurityScriptKind kind, int version, String sha256) {}
    public record Outcome(long findingId, HostSecurityScriptKind kind, String sessionId, String runId,
                          Status status, @JsonInclude(JsonInclude.Include.NON_NULL) Receipt receipt) {}

    /** Called after turn registration, inside the initial snapshot and submission transaction. */
    public static void bind(JdbcTemplate jdbc, FindingScriptRef ref, String sessionId, String runId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Generation binding requires transactional admission");
        }
        String first = lockActive(jdbc, ref, sessionId, runId);
        if (!runId.equals(first)) throw conflict();
        jdbc.update("""
                INSERT INTO host_security_script_generation
                    (session_id,actor_id,finding_id,agent_id,generation,kind,first_run_id)
                VALUES (?,?,?,?,?,?,?)
                """, sessionId, ref.actorId(), ref.findingId(), ref.agentId(), ref.generation(), ref.kind().name(), first);
    }

    private static String lockActive(JdbcTemplate jdbc, FindingScriptRef ref, String sessionId, String runId) {
        if (ref == null || sessionId == null || sessionId.isBlank() || runId == null || runId.isBlank()) throw conflict();
        var rows = jdbc.query("""
                SELECT s.id, a.run_id, initial.run_id
                FROM ai_chat_session s
                JOIN ai_chat_turn t ON t.session_id=s.id AND t.user_id=s.user_id
                JOIN ai_chat_run_attempt initial ON initial.turn_id=t.id AND initial.session_id=s.id AND initial.attempt_no=1
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=s.id AND a.run_id=t.active_run_id
                JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=s.id
                WHERE s.id=? AND s.user_id=? AND s.parent_session_id IS NULL AND s.archived_at IS NULL
                  AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL AND s.review_incident_ref IS NULL
                  AND a.run_id=? AND t.status='RUNNING' AND a.status='RUNNING' AND r.status='RUNNING'
                  AND t.finished_at IS NULL AND a.finished_at IS NULL AND r.finished=FALSE
                FOR UPDATE
                """, (rs, n) -> {
            if (!sessionId.equals(rs.getString(1)) || !runId.equals(rs.getString(2))) throw conflict();
            return rs.getString(3);
        }, sessionId, ref.actorId(), runId);
        if (rows.size() != 1) throw conflict();

        var hosts = jdbc.queryForList("SELECT f.agent_id FROM host_security_finding f " + LIVE_HOST
                + "WHERE f.id=? AND f.generation=? FOR UPDATE", String.class, ref.findingId(), ref.generation());
        if (!hosts.equals(List.of(ref.agentId()))) throw BusinessException.coded(409, "TARGET_GENERATION_CHANGED");
        return rows.get(0);
    }

    void lockForSave(FindingScriptRef ref, String sessionId, String runId, String invocationId) {
        String first = lockActive(jdbc, ref, sessionId, runId);
        var roots = jdbc.queryForList("""
                SELECT first_run_id FROM host_security_script_generation
                WHERE session_id=? AND actor_id=? AND finding_id=? AND agent_id=? AND generation=? AND kind=?
                  AND version_id IS NULL FOR UPDATE
                """, String.class, sessionId, ref.actorId(), ref.findingId(), ref.agentId(), ref.generation(), ref.kind().name());
        if (!roots.equals(List.of(first))) throw conflict();
        requireCallback(ref, sessionId, runId, invocationId);
    }

    void record(FindingScriptRef ref, String sessionId, String runId, String invocationId,
                HostSecurityScriptVersionVO version) {
        if (!version.findingId().equals(ref.findingId()) || version.kind() != ref.kind()
                || !version.createdBy().equals(ref.actorId()) || jdbc.update("""
                UPDATE host_security_script_generation
                SET saved_run_id=?, invocation_id=?, version_id=?, version_number=?, sha256=?
                WHERE session_id=? AND version_id IS NULL
                """, runId, invocationId, version.id(), version.version(), version.sha256(), sessionId) != 1) {
            throw conflict();
        }
        // A stop can reach the in-process owner before the STOPPING snapshot is durable.
        requireCallback(ref, sessionId, runId, invocationId);
    }

    private static void requireCallback(FindingScriptRef ref, String sessionId, String runId, String invocationId) {
        var run = OrchestrationRun.current();
        var call = ServerToolInvocation.current();
        if (run == null || !sessionId.equals(run.sessionId()) || !runId.equals(run.runId()) || run.isDelegated()
                || run.isCancelled() || run.isStoppedByUser() || run.isFailed() || run.isWaitingInput()
                || Thread.currentThread().isInterrupted() || call == null || invocationId == null
                || invocationId.isBlank() || !invocationId.equals(call.id()) || call.context() == null
                || !"saveSecurityFindingScript".equals(call.toolName()) || call.context().userId() != ref.actorId()
                || !sessionId.equals(call.context().sessionId()) || !ref.equals(call.context().links().generation())) {
            throw conflict();
        }
    }

    private static BusinessException conflict() {
        return BusinessException.coded(409, "GENERATION_BINDING_CONFLICT");
    }

    /** The submission ledger supplies only the original IDs. Neither model events nor a later turn can supply a receipt. */
    public Outcome outcome(FindingScriptRef ref, AiChatSubmissionService.Result submission) {
        String session = submission.sessionId();
        String first = submission.runId();
        var snapshot = submission.run();
        if (!"ASSOCIATED".equals(submission.status()) || session == null || first == null || submission.sessionUnavailable()
                || snapshot != null && (!session.equals(snapshot.sessionId()) || !first.equals(snapshot.runId()))) {
            return new Outcome(ref.findingId(), ref.kind(), null, null, Status.UNKNOWN, null);
        }
        var rows = jdbc.query("""
                SELECT g.session_id,g.first_run_id,g.agent_id,g.kind,t.status AS turn_status,t.active_run_id,
                       a.run_id,a.status AS attempt_status,r.status AS run_status,r.finished,
                       v.id,v.version,v.sha256,g.sha256 AS saved_hash
                FROM host_security_script_generation g
                JOIN host_security_finding f ON f.id=g.finding_id AND f.agent_id=g.agent_id AND f.generation=g.generation
                """ + LIVE_HOST + """
                JOIN ai_chat_session s ON s.id=g.session_id AND s.user_id=g.actor_id AND s.parent_session_id IS NULL
                    AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL AND s.review_incident_ref IS NULL
                JOIN ai_chat_run_attempt initial ON initial.run_id=g.first_run_id AND initial.session_id=s.id AND initial.attempt_no=1
                JOIN ai_chat_turn t ON t.id=initial.turn_id AND t.session_id=s.id AND t.user_id=g.actor_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=s.id
                LEFT JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=s.id
                LEFT JOIN ai_chat_run_attempt saved ON saved.run_id=g.saved_run_id AND saved.turn_id=t.id AND saved.session_id=s.id
                LEFT JOIN host_security_script_version v ON saved.run_id IS NOT NULL AND v.id=g.version_id
                    AND v.created_by=g.actor_id AND v.finding_id=g.finding_id AND v.kind=g.kind AND v.version=g.version_number
                WHERE g.session_id=? AND g.first_run_id=? AND g.actor_id=? AND g.finding_id=? AND g.generation=?
                ORDER BY a.attempt_no DESC LIMIT 1
                """, (rs, n) -> {
            if (!session.equals(rs.getString("session_id")) || !first.equals(rs.getString("first_run_id"))
                    || !ref.agentId().equals(rs.getString("agent_id")) || !ref.kind().name().equals(rs.getString("kind"))) {
                throw notFound();
            }
            Status status = status(rs);
            Receipt receipt = null;
            if (status == Status.COMPLETED && rs.getObject("id") != null
                    && rs.getString("sha256").equals(rs.getString("saved_hash"))) {
                receipt = new Receipt(rs.getLong("id"), ref.findingId(), ref.kind(), rs.getInt("version"), rs.getString("sha256"));
            }
            return new Outcome(ref.findingId(), ref.kind(), session, first, status, receipt);
        }, session, first, ref.actorId(), ref.findingId(), ref.generation());
        if (rows.isEmpty()) throw notFound();
        return rows.get(0);
    }

    private static Status status(ResultSet rs) throws SQLException {
        String turn = rs.getString("turn_status");
        String attempt = rs.getString("attempt_status");
        String run = rs.getString("run_status");
        String active = rs.getString("active_run_id");
        if ("CANCELLED".equals(turn)) return Status.CANCELLED;
        if ("FAILED".equals(turn)) return Status.FAILED;
        if ("UNKNOWN".equals(turn) || run == null) return Status.UNKNOWN;
        if (active != null && !active.equals(rs.getString("run_id"))) return Status.UNKNOWN;
        if (!rs.getBoolean("finished")) return Status.RUNNING;
        return switch (turn) {
            case "WAITING_APPROVAL", "WAITING_QUESTION" -> active != null && "SUSPENDED".equals(attempt)
                    && "WAITING_INPUT".equals(run) ? Status.WAITING_INPUT : Status.UNKNOWN;
            case "COMPLETED" -> active == null && "COMPLETED".equals(attempt) && "COMPLETED".equals(run)
                    ? Status.COMPLETED : Status.UNKNOWN;
            case "RUNNING", "RESUMING" -> Status.RUNNING;
            default -> Status.UNKNOWN;
        };
    }

    private static BusinessException notFound() {
        return BusinessException.coded(404, "GENERATION_NOT_FOUND");
    }
}
