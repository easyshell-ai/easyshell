package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.service.AiAutoApproveService.Policy;
import com.easyshell.server.ai.service.AiAutoApproveService.PolicyRequest;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** The scope is resolved from business records, never from a client-selected policy type. */
@Component
@RequiredArgsConstructor
public class ScopedApprovalPolicies {
    private final JdbcTemplate jdbc;
    private final AuditLogService audit;

    private record Scan(long id, long actor, String session, String active, String status,
                        String turn, String run, boolean finished, String type) {}
    private record Session(String id, long owner, String username) {}
    private record Scope(Session session, Scan scan) {
        Long scanId() { return scan == null ? null : scan.id(); }
    }
    private record Stored(Long scanId, Policy policy) {}

    private Scope scope(long actor, String session, boolean lock) {
        if (session == null || session.isBlank() || session.length() > 64) {
            throw new BusinessException(400, "SESSION_ID_REQUIRED");
        }
        String normalized = session.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("ops_")) throw unavailable();
        // Stop and approval serialize on the investigation first. Admission of a new investigation
        // instead holds the blank session lock, so recheck reservations after acquiring it below.
        var scans = jdbc.query("""
                SELECT id,actor_user_id,ai_session_id,active_session_id,status,ai_turn_id,ai_run_id,finished_at,scan_type
                FROM host_security_scan WHERE ai_session_id=? OR active_session_id=?
                """ + (lock ? " FOR UPDATE" : ""), (rs, n) -> new Scan(rs.getLong(1), rs.getLong(2),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                rs.getTimestamp(8) != null, rs.getString(9)), session, session);
        if (scans.size() > 1) throw unavailable();
        Scan scan = scans.isEmpty() ? null : scans.get(0);
        var roots = jdbc.query("""
                SELECT s.id,s.user_id,u.username FROM ai_chat_session s JOIN sys_user u ON u.id=? AND u.status=1
                WHERE s.id=? AND s.archived_at IS NULL AND s.parent_session_id IS NULL AND s.review_incident_ref IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_ops_start o WHERE o.session_id=s.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_ops_incident i WHERE i.session_id=s.id)
                """ + (lock ? " FOR UPDATE" : ""), (rs, n) -> new Session(rs.getString(1),
                rs.getLong(2), rs.getString(3)), actor, session);
        if (roots.size() != 1 || !session.equals(roots.get(0).id())) throw unavailable();
        var root = roots.get(0);
        if (scan != null) {
            if (actor != scan.actor() || actor != root.owner()) throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
            if (!session.equals(scan.session()) || lock && (!session.equals(scan.active()) || scan.finished()
                    || !List.of("PENDING", "RUNNING", "WAITING").contains(scan.status()))) throw unavailable();
        } else if (normalized.startsWith("scan_") || Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ai_chat_scan_action WHERE investigation_session_id=?)
                    OR EXISTS (SELECT 1 FROM host_security_scan WHERE ai_session_id=? OR active_session_id=?)
                """, Boolean.class, session, session, session))) {
            throw unavailable();
        }
        return new Scope(root, scan);
    }

    private Stored read(long actor, String session, boolean lock) {
        return jdbc.query("""
                SELECT scan_id,approval_mode,allow_low,allow_medium,allow_high,version,updated_at
                FROM ai_session_approval WHERE session_id=? AND actor_id=?
                """ + (lock ? " FOR UPDATE" : ""), (rs, n) -> {
            var levels = new ArrayList<String>();
            if (rs.getBoolean(3)) levels.add("LOW");
            if (rs.getBoolean(4)) levels.add("MEDIUM");
            if (rs.getBoolean(5)) levels.add("HIGH");
            return new Stored(rs.getObject(1, Long.class), new Policy(rs.getString(2), List.copyOf(levels),
                    rs.getLong(6), ChatTimestamps.toOffsetIso(rs.getObject(7, LocalDateTime.class))));
        }, session, actor).stream().findFirst().orElse(null);
    }

    private static Policy current(Scope scope, Stored stored) {
        if (stored == null) return new Policy("OFF", List.of(), 0, null);
        // A previously blank ordinary transcript can become a scan. Never inherit its grant or CAS token.
        if (!Objects.equals(scope.scanId(), stored.scanId())) {
            return new Policy("OFF", List.of(), stored.policy().version() + 1, null);
        }
        return stored.policy();
    }

    Policy get(long actor, String session) {
        return current(scope(actor, session, false), read(actor, session, false));
    }

    Policy write(long actor, String session, PolicyRequest request, String ip, boolean initial) {
        var scope = scope(actor, session, true);
        var stored = read(actor, session, true);
        var previous = current(scope, stored);
        if (initial) {
            if (actor != scope.session().owner() || stored != null && Objects.equals(stored.scanId(), scope.scanId())
                    || scope.scan() != null && (!"MANUAL".equals(scope.scan().type()) || !"PENDING".equals(scope.scan().status())
                            || scope.scan().run() != null || scope.scan().turn() != null)
                    || Boolean.TRUE.equals(jdbc.queryForObject(
                            "SELECT EXISTS (SELECT 1 FROM ai_chat_message WHERE session_id=?)", Boolean.class, session))) {
                throw unavailable();
            }
        } else if (request.version() != previous.version()) {
            throw conflict();
        }
        long version = Math.incrementExact(previous.version());
        var levels = request.levels();
        if (stored == null) {
            jdbc.update("""
                    INSERT INTO ai_session_approval(session_id,actor_id,scan_id,approval_mode,allow_low,allow_medium,allow_high,version)
                    VALUES(?,?,?,?,?,?,?,?)
                    """, session, actor, scope.scanId(), request.mode(), levels.contains("LOW"),
                    levels.contains("MEDIUM"), levels.contains("HIGH"), version);
        } else if (jdbc.update("""
                UPDATE ai_session_approval SET scan_id=?,approval_mode=?,allow_low=?,allow_medium=?,allow_high=?,
                    version=?,updated_at=CURRENT_TIMESTAMP(6) WHERE session_id=? AND actor_id=? AND version=?
                """, scope.scanId(), request.mode(), levels.contains("LOW"), levels.contains("MEDIUM"),
                levels.contains("HIGH"), version, session, actor, stored.policy().version()) != 1) {
            throw conflict();
        }
        var result = read(actor, session, true).policy();
        audit.logSync(actor, scope.session().username(), "AI_AUTO_APPROVE_POLICY", "ai_chat_session", session,
                "mode=" + result.mode() + ";levels=" + result.levels() + ";version=" + version
                        + ";scan=" + scope.scanId(), ip, "success");
        return result;
    }

    /** Called only after locking and validating the signed pending intent, in the same dispatch transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireDecision(DispatchConfirmation confirmation, DispatchProvenance provenance, List<Target> targets,
                                AiChatContinuationService continuations, String mode, String session, long version) {
        long actor = confirmation.getSubmittedBy();
        String task = confirmation.getPendingTaskId();
        if (!"ai_auto".equals(confirmation.getSource()) || provenance.source() == null
                || provenance.source().type() != DispatchSource.Type.CHAT_SESSION || provenance.actorUserId() != actor
                || !provenance.sessionId().equals(session) || version <= 0
                || !("FRONTEND".equals(mode) || "BACKEND".equals(mode))) throw unavailable();
        var wait = continuations.lockedByWaitRef(task);
        if (wait == null || !session.equals(wait.sessionId()) || wait.userId() != actor
                || !"MAIN".equals(wait.loopKind()) || !"RISK_CONFIRMATION".equals(wait.waitKind())
                || !"WAITING".equals(wait.state()) || !task.equals(wait.waitRef())
                || wait.answerJson() != null || wait.successorRunId() != null || wait.parentContinuationId() != null
                || wait.suspendedRunId().isBlank() || !"executeScript".equals(wait.pendingToolName())
                || wait.pendingToolCallId() == null || wait.pendingToolCallId().isBlank()) throw unavailable();
        ContinuationPayload payload;
        try {
            payload = continuations.payload(wait);
        } catch (IllegalStateException invalid) {
            throw unavailable();
        }
        if (!payload.enableTools() || !"BUILD".equals(payload.executionMode()) || payload.pendingInvocationId() == null
                || payload.subAgent() != null || !wait.pendingToolCallId().equals(payload.pendingToolCallId())
                || !Objects.equals(provenance.source().sourceIp(), payload.sourceIp())
                || payload.turnToolCalls() == null || payload.turnToolCalls().stream()
                        .filter(call -> wait.pendingToolCallId().equals(call.id()) && wait.pendingToolName().equals(call.name()))
                        .count() != 1) throw unavailable();
        String turn = requireAttempt(wait, payload.pendingInvocationId());
        var scope = scope(actor, session, true);
        var scan = scope.scan();
        var origin = payload.turnState();
        // A relayed chat, delegated execution or reference-only turn cannot borrow a site's personal approval.
        if (origin == null || origin.reviewOnly() || origin.retrievalOnly() || origin.incidentRef() != null
                || origin.siteInteractive() != (scan == null)) throw unavailable();
        if (scan != null) {
            if (!turn.equals(scan.turn()) || !wait.suspendedRunId().equals(scan.run())
                    || !("WAITING".equals(scan.status()) || "RUNNING".equals(scan.status()))
                    || !jdbc.queryForList("""
                            SELECT e.invocation_id FROM host_security_dispatch_evidence e
                            JOIN ai_resource_tool_call r ON r.invocation_id=e.invocation_id AND r.state='SUCCEEDED'
                            WHERE e.scan_id=? AND e.run_id=? AND e.session_id=? AND e.actor_user_id=?
                              AND e.task_id=? AND e.pending_confirmation=TRUE AND e.invocation_id=? FOR UPDATE
                            """, String.class, scan.id(), scan.run(), session, actor, task, payload.pendingInvocationId())
                            .equals(List.of(payload.pendingInvocationId()))) throw unavailable();
            var allowed = jdbc.query("SELECT agent_id,generation FROM host_security_scan_target WHERE scan_id=? FOR UPDATE",
                    (rs, n) -> new Target(rs.getString(1), rs.getLong(2)), scan.id());
            if (!provenance.resourceBound() || !allowed.containsAll(targets)) throw unavailable();
        } else if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM host_security_scan WHERE ai_run_id=? OR ai_turn_id=?)
                    OR EXISTS (SELECT 1 FROM host_security_dispatch_evidence WHERE invocation_id=?)
                """, Boolean.class, wait.suspendedRunId(), turn, payload.pendingInvocationId()))) throw unavailable();
        var policy = current(scope, read(actor, session, true));
        if (policy.version() != version || !mode.equals(policy.mode()) || !policy.levels().contains(confirmation.getRiskLevel())
                || !wait.expiresAt().isAfter(StorageTime.now()) || !confirmation.getExpiresAt().isAfter(StorageTime.now())) {
            throw conflict();
        }
        audit.logSync(actor, scope.session().username(), "DISPATCH_CONFIRMATION_AUTO_APPROVE", "task", task,
                "risk=" + confirmation.getRiskLevel() + ";mode=" + mode + ";version=" + version
                        + ";session=" + session + ";scan=" + scope.scanId(), null, "success");
    }

    /** The continuation commits before the origin finishes draining and projects WAITING_APPROVAL. */
    private String requireAttempt(AiChatContinuationService.Row wait, String invocation) {
        var turns = jdbc.queryForList("""
                SELECT t.id FROM ai_chat_shell_invocation i
                JOIN ai_chat_run_attempt a ON a.run_id=i.origin_run_id AND a.session_id=i.session_id
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.active_run_id=a.run_id
                    AND t.session_id=a.session_id AND t.user_id=i.actor_user_id
                JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=a.session_id
                WHERE i.invocation_id=? AND i.session_id=? AND i.actor_user_id=? AND i.origin_run_id=?
                  AND i.approval_task_id=? AND i.dispatched_task_id IS NULL AND i.tool_name='executeScript'
                  AND t.finished_at IS NULL AND a.finished_at IS NULL AND t.question_id IS NULL
                  AND ((t.status='RUNNING' AND a.status='RUNNING' AND t.approval_task_id IS NULL
                        AND ((r.status='RUNNING' AND r.finished=FALSE) OR (r.status='WAITING_INPUT' AND r.finished=TRUE)))
                    OR (t.status='WAITING_APPROVAL' AND t.approval_task_id=i.approval_task_id
                        AND a.status='SUSPENDED' AND r.status='WAITING_INPUT' AND r.finished=TRUE))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt b WHERE b.turn_id=t.id AND b.attempt_no>a.attempt_no)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_turn u WHERE u.session_id=t.session_id AND u.id<>t.id
                                  AND (u.finished_at IS NULL OR u.created_at>t.created_at
                                       OR (u.created_at=t.created_at AND u.id>t.id)))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation c WHERE c.session_id=t.session_id
                                  AND c.id<>? AND c.state IN ('WAITING','READY','RESUMING'))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=t.session_id
                                  AND x.run_id<>r.run_id AND (x.run_order>r.run_order OR x.finished=FALSE))
                FOR UPDATE
                """, String.class, invocation, wait.sessionId(), wait.userId(), wait.suspendedRunId(), wait.waitRef(), wait.id());
        if (turns.size() != 1) throw unavailable();
        return turns.get(0);
    }

    private static BusinessException unavailable() { return new BusinessException(409, "AUTO_APPROVE_SCOPE_UNAVAILABLE"); }
    private static BusinessException conflict() { return new BusinessException(409, "AUTO_APPROVE_POLICY_CHANGED"); }
}
