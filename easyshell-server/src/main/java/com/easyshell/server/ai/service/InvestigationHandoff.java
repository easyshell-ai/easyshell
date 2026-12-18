package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.service.AiChatContinuationService.Row;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService.AttemptCheck;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.InvestigationRef;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** The origin must still own the wait. A conflicting owner cannot receive even a stale-turn notice. */
record InvestigationHandoff(InvestigationRef scan, String turnId, boolean legacyManual) {
    static final class Conflict extends BusinessException {
        Conflict() { super(409, "SCAN_CONTINUATION_CONFLICT"); }
    }

    record Binding(ChatSessionLinks links, InvestigationHandoff investigation) {}

    static Binding resolve(JdbcTemplate jdbc, Row wait, ChatSessionLinks saved, boolean lock) {
        ChatSessionLinks current;
        try {
            current = ChatSessionLinks.read(jdbc, wait.sessionId());
        } catch (ChatAdmissionRejection ambiguous) {
            throw new Conflict();
        }
        if (current.investigation() || saved != null && saved.investigation()) {
            // Historical waits may have no links or just the protection flag. Require the exact
            // suspended run, turn and actor before upgrading either form to the live reference.
            if (current.scan() == null || saved != null && (!saved.investigation()
                    || saved.scan() != null && !saved.scan().equals(current.scan()))) throw new Conflict();
            boolean legacyManual = current.scan().type() == HostSecurityScanType.MANUAL
                    && (saved == null || saved.scan() == null);
            return new Binding(current, origin(jdbc, wait, current.scan(), null, lock, legacyManual));
        }
        if (saved != null && !saved.equals(current)) {
            throw new ChatAdmissionRejection(409, "SESSION_BINDING_CONFLICT");
        }
        return new Binding(current, null);
    }

    /** A decision may race settlement. Admission has already inserted exactly one new, private snapshot. */
    private static InvestigationHandoff origin(JdbcTemplate jdbc, Row wait, InvestigationRef scan,
                                               String successor, boolean lock, boolean legacyManual) {
        if (scan == null || scan.actorId() != wait.userId() || !"MAIN".equals(wait.loopKind())
                || wait.suspendedRunId().isBlank()) throw new Conflict();
        boolean approval = "RISK_CONFIRMATION".equals(wait.waitKind());
        var matches = jdbc.query("""
                SELECT t.id,s.ai_turn_id,s.ai_run_id,s.active_session_id,a.run_id,r.run_id AS snapshot_run,
                       t.active_run_id,t.session_id,t.approval_task_id,t.question_id,t.status
                FROM host_security_scan s
                JOIN ai_chat_session root ON root.id=s.ai_session_id AND root.user_id=s.actor_user_id
                JOIN ai_chat_turn t ON t.id=s.ai_turn_id AND t.session_id=root.id AND t.user_id=root.user_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=t.session_id AND a.run_id=t.active_run_id
                JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=a.session_id
                WHERE s.id=? AND s.ai_run_id=t.active_run_id AND s.active_session_id=root.id
                  AND t.session_id=? AND t.user_id=? AND t.active_run_id=?
                  AND root.archived_at IS NULL AND root.parent_session_id IS NULL AND root.resource_agent_id IS NULL
                  AND root.workspace_cluster_id IS NULL AND root.review_incident_ref IS NULL
                  AND s.status IN ('WAITING','RUNNING') AND s.finished_at IS NULL
                  AND t.finished_at IS NULL AND a.finished_at IS NULL
                  AND ((s.status='RUNNING' AND t.status='RUNNING' AND a.status='RUNNING'
                        AND t.approval_task_id IS NULL AND t.question_id IS NULL
                        AND ((r.status='RUNNING' AND r.finished=FALSE) OR (r.status='WAITING_INPUT' AND r.finished=TRUE)))
                    OR (a.status='SUSPENDED' AND r.status='WAITING_INPUT' AND r.finished=TRUE
                        AND ((t.status='WAITING_APPROVAL' AND t.approval_task_id=? AND t.question_id IS NULL)
                          OR (t.status='WAITING_QUESTION' AND t.question_id=? AND t.approval_task_id IS NULL))))
                  AND NOT EXISTS (SELECT 1 FROM host_security_scan h WHERE h.id<>s.id
                                  AND (h.ai_run_id=s.ai_run_id OR h.ai_turn_id=s.ai_turn_id))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt b WHERE b.turn_id=t.id AND b.attempt_no>a.attempt_no)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_turn u WHERE u.session_id=t.session_id AND u.id<>t.id
                                  AND (u.finished_at IS NULL OR u.created_at>t.created_at
                                       OR (u.created_at=t.created_at AND u.id>t.id)))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation c WHERE c.session_id=t.session_id
                                  AND c.id<>? AND c.state IN ('WAITING','READY','RESUMING'))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=t.session_id
                                  AND x.run_id<>r.run_id AND x.run_id<>? AND (x.run_order>r.run_order OR x.finished=FALSE))
                """ + (lock ? " FOR UPDATE" : ""), (rs, n) -> {
            String turn = rs.getString("id");
            String run = wait.suspendedRunId();
            if (!turn.equals(rs.getString("ai_turn_id")) || !wait.sessionId().equals(rs.getString("session_id"))
                    || !wait.sessionId().equals(rs.getString("active_session_id"))
                    || !run.equals(rs.getString("ai_run_id")) || !run.equals(rs.getString("active_run_id"))
                    || !run.equals(rs.getString("run_id")) || !run.equals(rs.getString("snapshot_run"))
                    || !"RUNNING".equals(rs.getString("status"))
                       && !wait.waitRef().equals(rs.getString(approval ? "approval_task_id" : "question_id"))) {
                throw new Conflict();
            }
            return new InvestigationHandoff(scan, turn, legacyManual);
        }, scan.scanId(), wait.sessionId(), wait.userId(), wait.suspendedRunId(),
                approval ? wait.waitRef() : null, approval ? null : wait.waitRef(), wait.id(),
                successor == null ? wait.suspendedRunId() : successor);
        if (matches.size() != 1) throw new Conflict();
        var original = matches.get(0);
        original.requireLaunch(jdbc, wait.sessionId(), wait.suspendedRunId(), lock ? AttemptCheck.LOCKED : AttemptCheck.ORIGIN);
        return original;
    }

    private void requireLaunch(JdbcTemplate jdbc, String session, String run, AttemptCheck check) {
        if (scan.occurrenceId() != null) {
            AiScheduleOccurrenceService.requireScanAttempt(jdbc, scan, run, check);
        } else if (legacyManual) {
            // Before a scan ID was saved in the wait, the original submission bound the first attempt.
            String key = HostSecurityScanService.manualStartKey(scan.scanId());
            String digest = AiChatSubmissionService.digest(key.getBytes(StandardCharsets.UTF_8));
            var receipts = jdbc.queryForList("""
                    SELECT s.session_id FROM ai_chat_submission s
                    JOIN ai_chat_run_attempt a ON a.run_id=s.run_id AND a.session_id=s.session_id
                    WHERE s.user_id=? AND s.key_digest=? AND s.state='ASSOCIATED' AND s.session_id=?
                      AND s.queue_binding IS NULL AND s.review_from_session_id IS NULL
                      AND a.turn_id=? AND a.attempt_no=1
                    """ + (check == AttemptCheck.LOCKED ? " FOR UPDATE" : ""),
                    String.class, scan.actorId(), digest, session, turnId);
            if (!receipts.equals(List.of(session))) throw new Conflict();
        }
    }

    void requireLockedOrigin(JdbcTemplate jdbc, Row claim, Row locked, String successor) {
        if (!claim.equals(locked) || !equals(origin(jdbc, claim, scan, successor, true, legacyManual))) {
            throw new Conflict();
        }
    }

    void lockOwner(JdbcTemplate jdbc, Row claim) {
        if (!jdbc.queryForList("SELECT id FROM host_security_scan WHERE id=? FOR UPDATE", Long.class, scan.scanId())
                .equals(List.of(scan.scanId()))) throw new Conflict();
        if (!jdbc.queryForList("SELECT id FROM ai_chat_session WHERE id=? AND user_id=? FOR UPDATE",
                String.class, claim.sessionId(), scan.actorId()).equals(List.of(claim.sessionId()))) throw new Conflict();
        ChatSessionLinks.forScan(scan).requireCurrent(jdbc, claim.sessionId());
    }

    /** Verify the committed attempt again at subscription, independent of the turn event listener. */
    void requireSuccessor(JdbcTemplate jdbc, Row claim, String run) {
        var matched = jdbc.queryForList("""
                SELECT h.ai_run_id FROM host_security_scan h
                JOIN ai_chat_session s ON s.id=h.ai_session_id AND s.user_id=h.actor_user_id
                JOIN ai_chat_turn t ON t.id=h.ai_turn_id AND t.active_run_id=h.ai_run_id
                    AND t.session_id=s.id AND t.user_id=s.user_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.run_id=t.active_run_id AND a.session_id=s.id
                JOIN ai_chat_run_attempt prior ON prior.turn_id=t.id AND prior.run_id=? AND prior.session_id=s.id
                    AND prior.attempt_no=a.attempt_no-1 AND prior.status='SUSPENDED'
                JOIN ai_chat_continuation c ON c.session_id=s.id AND c.user_id=s.user_id AND c.id=?
                    AND c.suspended_run_id=prior.run_id AND c.state='RESUMED' AND c.successor_run_id=a.run_id
                JOIN ai_chat_run_snapshot r ON r.session_id=s.id AND r.run_id=a.run_id
                WHERE h.id=? AND h.ai_run_id=? AND t.id=? AND s.id=? AND s.user_id=?
                  AND s.archived_at IS NULL AND s.parent_session_id IS NULL AND s.resource_agent_id IS NULL
                  AND s.workspace_cluster_id IS NULL AND s.review_incident_ref IS NULL
                  AND h.active_session_id=s.id AND h.status='RUNNING' AND h.finished_at IS NULL
                  AND t.status='RUNNING' AND t.finished_at IS NULL AND a.status='RUNNING' AND a.finished_at IS NULL
                  AND r.status='RUNNING' AND r.finished=FALSE
                  AND NOT EXISTS (SELECT 1 FROM host_security_scan other WHERE other.id<>h.id
                                  AND (other.ai_run_id=h.ai_run_id OR other.ai_turn_id=h.ai_turn_id))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt b WHERE b.turn_id=t.id AND b.attempt_no>a.attempt_no)
                """, String.class, claim.suspendedRunId(), claim.id(), scan.scanId(), run, turnId,
                claim.sessionId(), scan.actorId());
        if (!matched.equals(List.of(run))) throw new Conflict();
        requireLaunch(jdbc, claim.sessionId(), run, AttemptCheck.SUCCESSOR);
    }
}
