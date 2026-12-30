package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;

/**
 * The single writer and projection for a user-visible chat turn. A turn spans one user
 * request and any number of run attempts (initial execution, approval/question resume).
 *
 * <p>Readers (sidebar, scan detail, notifications) must use this service instead of
 * inferring business state from {@code ai_chat_run_snapshot.status == WAITING_INPUT}.
 * The raw run flag remains the execution fact; it is not the user-visible wait state.</p>
 */
@Service
public class ChatTurnService {
    private static final Logger log = LoggerFactory.getLogger(ChatTurnService.class);
    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED", "UNKNOWN");
    private static final Set<String> WAITING = Set.of("WAITING_APPROVAL", "WAITING_QUESTION");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ApplicationEventPublisher events;

    public ChatTurnService(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                           ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.events = events;
    }

    public record Turn(String id, String sessionId, Long userId, String status, String activeRunId,
                       String approvalTaskId, String questionId, String lastError,
                       LocalDateTime createdAt, LocalDateTime updatedAt, LocalDateTime finishedAt) {
        public boolean terminal() { return TERMINAL.contains(status); }
        public boolean waiting() { return WAITING.contains(status); }
    }

    public record Attempt(String runId, String turnId, String sessionId, int attemptNo,
                          String status, Long assistantMessageId, String lastError,
                          LocalDateTime startedAt, LocalDateTime finishedAt) {
        public boolean finished() { return finishedAt != null; }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Turn startDelegation(AiToolContext child, String parentId, String runId, AiChatMessage task) {
        var turn = startFollowUp(child.sessionId(), child.userId(), runId);
        ChatInputs.direct(jdbc, child.sessionId(), child.userId(), runId, task,
                new ChatInputs.Origin(ChatInputs.Kind.DELEGATION, null, parentId));
        return turn;
    }

    /** Strict scan/review registration joins the snapshot and the caller's binding. */
    @Transactional(propagation = Propagation.MANDATORY)
    Turn startFollowUp(String sessionId, Long actor, String runId) {
        if (!jdbc.queryForList("SELECT id FROM ai_chat_session WHERE id=? FOR UPDATE", String.class, sessionId)
                .equals(List.of(sessionId))) throw AiChatContinuationService.waitConflict();
        // A continuation handoff also locks its wait before its turn.
        if (!jdbc.queryForList("""
                SELECT id FROM ai_chat_continuation
                WHERE session_id=? AND state IN ('WAITING','READY','RESUMING') LIMIT 1 FOR UPDATE
                """, String.class, sessionId).isEmpty()) {
            throw new BusinessException(409, "Session is no longer idle");
        }
        lockMessageTurn(sessionId, actor, null);
        return registerMessage(sessionId, actor, runId, null, null);
    }

    /** Called after the session, question and continuation locks, before binding a new run. */
    Turn lockMessageTurn(String sessionId, Long actor, AiChatContinuationService.MessageWait wait) {
        Turn current = latestForUpdate(sessionId);
        // The session lock excludes a new owner. A later terminal projection cannot hide an older live turn.
        if (current != null && !jdbc.queryForList("""
                SELECT id FROM ai_chat_turn WHERE session_id=? AND id<>?
                  AND (active_run_id IS NOT NULL OR status NOT IN ('COMPLETED','FAILED','CANCELLED','UNKNOWN'))
                LIMIT 1
                """, String.class, sessionId, current.id()).isEmpty()) throw AiChatContinuationService.waitConflict();
        if (wait == null) {
            if (current == null || current.terminal() && current.activeRunId() == null) return null;
            throw AiChatContinuationService.waitConflict();
        }
        if (current == null || !matchesWait(current, "QUESTION", wait.ref()) || current.finishedAt() != null
                || !actor.equals(current.userId()) || !sessionId.equals(current.sessionId())
                || !wait.runId().equals(current.activeRunId())) throw AiChatContinuationService.waitConflict();
        if (!jdbc.queryForList("SELECT id FROM ai_chat_turn WHERE active_run_id=? LIMIT 2",
                String.class, wait.runId()).equals(List.of(current.id()))) throw AiChatContinuationService.waitConflict();
        requireSingleSuspension(current);
        return current;
    }

    private void requireSingleSuspension(Turn turn) {
        var attempts = jdbc.query("""
                SELECT * FROM ai_chat_run_attempt WHERE turn_id=? ORDER BY attempt_no DESC LIMIT 1 FOR UPDATE
                """, (rs, n) -> mapAttempt(rs), turn.id());
        if (attempts.isEmpty()) throw AiChatContinuationService.waitConflict();
        Attempt latest = attempts.get(0);
        if (!turn.activeRunId().equals(latest.runId()) || !turn.id().equals(latest.turnId())
                || !turn.sessionId().equals(latest.sessionId()) || latest.finished()
                || !"SUSPENDED".equals(latest.status()) || "SUPERSEDED_BY_RESUME".equals(latest.lastError())) {
            throw AiChatContinuationService.waitConflict();
        }
        // Resume keeps previous suspensions open but marks them as superseded.
        if (!jdbc.queryForList("""
                SELECT run_id FROM ai_chat_run_attempt WHERE turn_id=? AND attempt_no<? AND finished_at IS NULL
                  AND (session_id<>? OR status<>'SUSPENDED' OR last_error IS NULL OR last_error<>'SUPERSEDED_BY_RESUME')
                LIMIT 1
                """, String.class, turn.id(), latest.attemptNo(), turn.sessionId()).isEmpty()) {
            throw AiChatContinuationService.waitConflict();
        }
    }

    Turn cancelMessageWait(Turn current) {
        String reason = "SUPERSEDED_BY_USER_MESSAGE";
        finishAttempt(current.activeRunId(), "CANCELLED", reason);
        finishTurn(current.id(), "CANCELLED", reason);
        return findById(current.id());
    }

    Turn registerMessage(String sessionId, Long actor, String runId, String authorizationDigest, String runtimeDigest) {
        var turn = insertRunningTurn(sessionId, actor, runId, authorizationDigest, runtimeDigest);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,started_at)
                VALUES(?,?,?,1,'RUNNING',NOW(6))
                """, runId, turn.id(), sessionId);
        return turn;
    }

    /**
     * Called from the run admission callback, before the source is subscribed.
     *
     * @param newUserTurn true for a new user message, false when resuming an existing turn
     */
    public void onRunStarted(String sessionId, Long userId, String runId,
                             String authorizationDigest, String runtimeDigest,
                             boolean newUserTurn) {
        if (sessionId == null || userId == null || runId == null) return;
        Turn changed = null;
        try {
            changed = transaction.execute(status -> {
                Turn current = latestForUpdate(sessionId);
                if (current != null && newUserTurn && !current.terminal()) {
                    // Only the locked message admission may replace an outstanding user decision.
                    throw AiChatContinuationService.waitConflict();
                }
                Turn turn;
                if (current == null || current.terminal()) {
                    turn = insertRunningTurn(sessionId, userId, runId, authorizationDigest, runtimeDigest);
                } else {
                    jdbc.update("UPDATE ai_chat_turn SET status='RUNNING',active_run_id=?,"
                                    + "approval_task_id=NULL,question_id=NULL,last_error=NULL,"
                                    + "authorization_digest=COALESCE(?,authorization_digest),"
                                    + "runtime_digest=COALESCE(?,runtime_digest),"
                                    + "updated_at=NOW(6),finished_at=NULL,version=version+1 WHERE id=?",
                            runId, authorizationDigest, runtimeDigest, current.id());
                    turn = findById(current.id());
                }
                // A fast resume may start before the suspended run's finalizer publishes its
                // WAITING_INPUT end event. Close its attempt here; the late event is ignored.
                jdbc.update("UPDATE ai_chat_run_attempt SET status='SUSPENDED',last_error=?,"
                                + "finished_at=NULL WHERE turn_id=? AND run_id<>? AND finished_at IS NULL",
                        "SUPERSEDED_BY_RESUME", turn.id(), runId);
                int attemptNo = jdbc.queryForObject(
                        "SELECT COALESCE(MAX(attempt_no),0)+1 FROM ai_chat_run_attempt WHERE turn_id=?",
                        Integer.class, turn.id());
                int updated = jdbc.update("UPDATE ai_chat_run_attempt SET turn_id=?,session_id=?,"
                                + "attempt_no=?,status='RUNNING',last_error=NULL,started_at=NOW(6),"
                                + "finished_at=NULL WHERE run_id=?",
                        turn.id(), sessionId, attemptNo, runId);
                if (updated == 0) {
                    jdbc.update("INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,"
                                    + "status,started_at) VALUES(?,?,?,?, 'RUNNING',NOW(6))",
                            runId, turn.id(), sessionId, attemptNo);
                }
                return turn;
            });
        } catch (ChatAdmissionRejection rejected) {
            throw rejected;
        } catch (RuntimeException failure) {
            log.warn("CHAT_TURN_START_FAILED session={} run={} exception={}", sessionId, runId,
                    failure.getClass().getSimpleName());
        }
        publish(changed);
    }

    /** Register the exact successor inside the durable admission transaction. */
    Turn registerResume(AiChatContinuationService.Row claim, String runId,
                        String authorizationDigest, String runtimeDigest) {
        Turn turn = claim.suspendedRunId().isBlank() ? null : findByRunForUpdate(claim.suspendedRunId());
        if (turn == null) {
            // A wait predating turn tracking can start its own projection. Never adopt a different turn.
            if (latestForUpdate(claim.sessionId()) != null) throw new SupersededResume();
            turn = insertRunningTurn(claim.sessionId(), claim.userId(), runId, authorizationDigest, runtimeDigest);
        } else {
            if (turn.terminal() || !claim.sessionId().equals(turn.sessionId())
                    || !claim.userId().equals(turn.userId())) throw new SupersededResume();
            if (turn.waiting() && !Objects.equals(claim.waitRef(), "RISK_CONFIRMATION".equals(claim.waitKind())
                    ? turn.approvalTaskId() : turn.questionId())) throw new SupersededResume();
            jdbc.update("""
                    UPDATE ai_chat_turn SET status='RUNNING',active_run_id=?,approval_task_id=NULL,question_id=NULL,
                        last_error=NULL,authorization_digest=COALESCE(?,authorization_digest),
                        runtime_digest=COALESCE(?,runtime_digest),updated_at=NOW(6),finished_at=NULL,version=version+1
                    WHERE id=?
                    """, runId, authorizationDigest, runtimeDigest, turn.id());
            int suspended = jdbc.update("""
                    UPDATE ai_chat_run_attempt SET status='SUSPENDED',last_error='SUPERSEDED_BY_RESUME'
                    WHERE turn_id=? AND run_id=? AND session_id=? AND finished_at IS NULL
                    """, turn.id(), claim.suspendedRunId(), claim.sessionId());
            if (suspended != 1) throw new SupersededResume();
        }
        int attemptNo = jdbc.queryForObject(
                "SELECT COALESCE(MAX(attempt_no),0)+1 FROM ai_chat_run_attempt WHERE turn_id=?",
                Integer.class, turn.id());
        jdbc.update("INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,started_at) "
                        + "VALUES(?,?,?,?,'RUNNING',NOW(6))",
                runId, turn.id(), claim.sessionId(), attemptNo);
        return findById(turn.id());
    }

    static final class SupersededResume extends RuntimeException { }

    /** A wait can predate turn tracking. A conflicting projection must not be adopted or repaired. */
    record InterruptedProjection(Turn turn) {}

    @Transactional(propagation = Propagation.MANDATORY)
    InterruptedProjection interruptSuspension(AiChatContinuationService.Row wait, String outcome) {
        var owners = jdbc.query("SELECT * FROM ai_chat_turn WHERE active_run_id=? LIMIT 2 FOR UPDATE",
                (rs, n) -> map(rs), wait.suspendedRunId());
        if (owners.size() > 1) return null;
        var attempts = jdbc.query("SELECT * FROM ai_chat_run_attempt WHERE run_id=? FOR UPDATE",
                (rs, n) -> mapAttempt(rs), wait.suspendedRunId());
        if (owners.isEmpty()) {
            if (attempts.isEmpty()) return new InterruptedProjection(null);
            var previous = attempts.get(0);
            return previous.finished() && previous.sessionId().equals(wait.sessionId())
                    && previous.runId().equals(wait.suspendedRunId()) && !"WAITING_INPUT".equals(outcome)
                    ? new InterruptedProjection(null) : null;
        }
        Turn turn = owners.get(0);
        if (turn.finishedAt() != null || !turn.sessionId().equals(wait.sessionId())
                || !turn.userId().equals(wait.userId()) || !wait.suspendedRunId().equals(turn.activeRunId())
                || attempts.size() != 1) return null;
        var attempt = attempts.get(0);
        if (!attempt.turnId().equals(turn.id()) || !attempt.sessionId().equals(turn.sessionId())
                || !attempt.runId().equals(turn.activeRunId()) || attempt.finished()) return null;
        if (turn.waiting()) {
            if (!"SUSPENDED".equals(attempt.status()) || !matchesWait(turn, wait.waitKind(), wait.waitRef())) return null;
        } else if (!"RUNNING".equals(turn.status()) || !"RUNNING".equals(attempt.status())
                || turn.questionId() != null || turn.approvalTaskId() != null) return null;
        // Project an existing terminal fact verbatim. Only a suspended attempt is now interrupted.
        String status = outcome == null || "WAITING_INPUT".equals(outcome) ? AiChatContinuationService.INTERRUPTED : outcome;
        return new InterruptedProjection(applyRunEnd(turn, new ChatRunEndedEvent(
                wait.sessionId(), wait.suspendedRunId(), status, false, false)));
    }

    private static boolean matchesWait(Turn turn, String kind, String ref) {
        return "RISK_CONFIRMATION".equals(kind)
                ? "WAITING_APPROVAL".equals(turn.status()) && turn.questionId() == null && ref.equals(turn.approvalTaskId())
                : "WAITING_QUESTION".equals(turn.status()) && turn.approvalTaskId() == null && ref.equals(turn.questionId());
    }

    private Turn insertRunningTurn(String sessionId, Long userId, String runId,
                                   String authorizationDigest, String runtimeDigest) {
        String id = "turn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id,"
                        + "authorization_digest,runtime_digest,created_at,updated_at,version) "
                        + "VALUES(?,?,?,'RUNNING',?,?,?,NOW(6),NOW(6),0)",
                id, sessionId, userId, runId, authorizationDigest, runtimeDigest);
        return findById(id);
    }

    /** A run ended; project its terminal/waiting fact onto the owning turn. */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @EventListener
    public void onRunEnded(ChatRunEndedEvent event) {
        if (event == null || event.sessionId() == null || event.runId() == null) return;
        Turn changed = null;
        try {
            changed = transaction.execute(status -> applyRunEnd(event));
        } catch (RuntimeException failure) {
            log.warn("CHAT_TURN_END_FAILED session={} run={} exception={}", event.sessionId(),
                    event.runId(), failure.getClass().getSimpleName());
        }
        publish(changed);
    }

    /**
     * A resumed attempt could not start (authorization drift, missing attachment, lease loss).
     * Only the attempt that still owns the turn may terminalize it.
     */
    public void markRunFailed(String sessionId, String runId, String reason) {
        if (sessionId == null || runId == null || runId.isBlank()) return;
        Turn changed = null;
        try {
            changed = transaction.execute(status -> {
                Turn turn = findByRunForUpdate(runId);
                if (turn == null || turn.terminal() || !sessionId.equals(turn.sessionId())) return null;
                finishAttempt(runId, "FAILED", reason);
                finishTurn(turn.id(), "FAILED", reason);
                return findById(turn.id());
            });
        } catch (RuntimeException failure) {
            log.warn("CHAT_TURN_FAIL_FAILED session={} run={} exception={}", sessionId, runId,
                    failure.getClass().getSimpleName());
        }
        publish(changed);
    }

    /** A waiting question/continuation expired or was cancelled without a new attempt. */
    public void markWaitClosed(String sessionId, String terminalStatus, String reason) {
        closeWait(sessionId, null, null, terminalStatus, reason);
    }

    public void markWaitClosed(String sessionId, String runId, String terminalStatus, String reason) {
        if (runId == null || runId.isBlank()) return;
        closeWait(sessionId, runId, null, terminalStatus, reason);
    }

    public void markQuestionExpired(String sessionId, String runId, String questionId) {
        if (runId == null || runId.isBlank() || questionId == null) return;
        closeWait(sessionId, runId, questionId, "CANCELLED", "QUESTION_EXPIRED");
    }

    private void closeWait(String sessionId, String runId, String questionId, String terminalStatus, String reason) {
        if (sessionId == null) return;
        String target = TERMINAL.contains(terminalStatus) ? terminalStatus : "CANCELLED";
        Turn changed = null;
        try {
            changed = transaction.execute(status -> {
                Turn turn = runId == null ? latestForUpdate(sessionId) : findByRunForUpdate(runId);
                if (turn == null || !turn.waiting() || !sessionId.equals(turn.sessionId())) return null;
                if (questionId != null && !questionId.equals(turn.questionId())) return null;
                if (questionId != null) {
                    Wait wait = waitForRun(sessionId, runId);
                    if (wait != null && (wait.childAsk() || wait.mainAsk())) {
                        // The question clock can expire before the run finishes publishing its wait.
                        if (!questionId.equals(wait.ref()) || !AiChatContinuationService.EXPIRED.equals(wait.state())) {
                            return null;
                        }
                        return closeEndedWait(turn, wait);
                    }
                }
                finishAttempt(turn.activeRunId(), target, reason);
                finishTurn(turn.id(), target, reason);
                return findById(turn.id());
            });
        } catch (RuntimeException failure) {
            log.warn("CHAT_TURN_WAIT_CLOSE_FAILED session={} exception={}", sessionId,
                    failure.getClass().getSimpleName());
        }
        publish(changed);
    }

    public Turn current(String sessionId) {
        if (sessionId == null) return null;
        try {
            return jdbc.query("SELECT * FROM ai_chat_turn WHERE session_id=? "
                            + "ORDER BY created_at DESC, id DESC LIMIT 1",
                    (rs, n) -> map(rs), sessionId).stream().findFirst().orElse(null);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Latest turn per session, for one read-only sidebar projection. */
    public Map<String, Turn> latestBySession() {
        try {
            List<Turn> turns = jdbc.query("SELECT t.* FROM ai_chat_turn t WHERE NOT EXISTS ("
                            + "SELECT 1 FROM ai_chat_turn x WHERE x.session_id=t.session_id "
                            + "AND (x.created_at>t.created_at OR (x.created_at=t.created_at AND x.id>t.id)))",
                    (rs, n) -> map(rs));
            Map<String, Turn> latest = new HashMap<>();
            turns.forEach(turn -> latest.put(turn.sessionId(), turn));
            return latest;
        } catch (RuntimeException unavailable) {
            return Map.of();
        }
    }

    public Turn findByRun(String runId) {
        if (runId == null) return null;
        try {
            return jdbc.query("SELECT * FROM ai_chat_turn WHERE active_run_id=? "
                            + "ORDER BY created_at DESC, id DESC LIMIT 1",
                    (rs, n) -> map(rs), runId).stream().findFirst().orElse(null);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    public List<Attempt> attempts(String turnId) {
        if (turnId == null) return List.of();
        try {
            return jdbc.query("SELECT * FROM ai_chat_run_attempt WHERE turn_id=? ORDER BY attempt_no",
                    (rs, n) -> mapAttempt(rs), turnId);
        } catch (RuntimeException unavailable) {
            return List.of();
        }
    }

    public void bindAssistantMessage(String runId, Long messageId) {
        if (runId == null || messageId == null) return;
        try {
            jdbc.update("UPDATE ai_chat_run_attempt SET assistant_message_id=? WHERE run_id=?",
                    messageId, runId);
        } catch (RuntimeException failure) {
            log.debug("CHAT_ATTEMPT_MESSAGE_BIND_FAILED run={} exception={}", runId,
                    failure.getClass().getSimpleName());
        }
    }

    /**
     * Compensation for missed events and restart races. Event handling is the primary path;
     * this only closes turns whose wait/run already ended without a projection.
     */
    @Scheduled(fixedDelay = 30000)
    public void reconcile() {
        List<Turn> waiting;
        try {
            // A queue of healthy old waits must not starve repairs for newer turns.
            waiting = jdbc.query("""
                    SELECT t.* FROM ai_chat_turn t WHERE t.status IN ('WAITING_APPROVAL','WAITING_QUESTION')
                    AND NOT EXISTS (
                        SELECT 1 FROM ai_chat_continuation c
                        WHERE c.session_id=t.session_id AND c.suspended_run_id=t.active_run_id
                        AND c.state IN ('WAITING','READY','RESUMING','RESUMED')
                    )
                    ORDER BY t.updated_at LIMIT 100
                    """, (rs, n) -> map(rs));
        } catch (RuntimeException unavailable) {
            return;
        }
        for (Turn turn : waiting) {
            try {
                reconcileWaiting(turn);
            } catch (RuntimeException failure) {
                log.warn("CHAT_TURN_WAIT_RECONCILE_FAILED turn={} exception={}", turn.id(),
                        failure.getClass().getSimpleName());
            }
        }
        List<Turn> running;
        try {
            running = jdbc.query("SELECT t.* FROM ai_chat_turn t JOIN ai_chat_run_snapshot r "
                    + "ON r.run_id=t.active_run_id WHERE t.status IN ('RUNNING','RESUMING') "
                    + "AND r.finished=TRUE ORDER BY t.updated_at LIMIT 100", (rs, n) -> map(rs));
        } catch (RuntimeException unavailable) {
            return;
        }
        for (Turn turn : running) {
            try {
                RunFact fact = runFact(turn.sessionId(), turn.activeRunId());
                if (fact == null || !fact.finished()) continue;
                ChatRunEndedEvent event = new ChatRunEndedEvent(turn.sessionId(), turn.activeRunId(),
                        fact.status(), false, "WAITING_INPUT".equals(fact.status()));
                Turn changed = transaction.execute(status -> applyRunEnd(event));
                publish(changed);
            } catch (RuntimeException failure) {
                log.warn("CHAT_TURN_RUN_RECONCILE_FAILED turn={} exception={}", turn.id(),
                        failure.getClass().getSimpleName());
            }
        }
    }

    private void reconcileWaiting(Turn turn) {
        Turn changed = transaction.execute(status -> {
            Turn locked = findByIdForUpdate(turn.id());
            if (locked == null || !locked.waiting()
                    || !Objects.equals(locked.activeRunId(), turn.activeRunId())) return null;
            Wait wait = waitForRun(locked.sessionId(), locked.activeRunId());
            // A different active reference is not authority to replace an already published wait.
            if (wait != null && wait.active()) return null;
            // Only actual admission can attach the successor. The historical wait is no failure.
            if (wait != null && AiChatContinuationService.RESUMED.equals(wait.state())) return null;

            if (wait == null) {
                RunFact run = runFact(locked.sessionId(), locked.activeRunId());
                if (run != null && !run.finished()) return null;
                if (run != null && !"WAITING_INPUT".equals(run.status())) {
                    return applyRunEnd(new ChatRunEndedEvent(locked.sessionId(), locked.activeRunId(),
                            run.status(), false, false));
                }
            }
            return closeEndedWait(locked, wait);
        });
        publish(changed);
    }

    private Turn applyRunEnd(ChatRunEndedEvent event) {
        Turn turn = findByRunForUpdate(event.runId());
        if (turn == null || turn.terminal() || !event.sessionId().equals(turn.sessionId())) return null;
        return applyRunEnd(turn, event);
    }

    private Turn applyRunEnd(Turn turn, ChatRunEndedEvent event) {
        String next = event.status();
        String approval = null;
        String question = null;
        String error = null;
        if ("WAITING_INPUT".equals(next)) {
            Wait wait = waitForRun(event.sessionId(), event.runId());
            if (wait != null && AiChatContinuationService.RESUMED.equals(wait.state())) return null;
            if (wait == null || !wait.active()) {
                return closeEndedWait(turn, wait);
            } else if ("RISK_CONFIRMATION".equals(wait.kind())) {
                next = "WAITING_APPROVAL";
                approval = wait.ref();
            } else {
                next = "WAITING_QUESTION";
                question = wait.ref();
            }
        } else if ("FAILED".equals(next) || "INTERRUPTED".equals(next)) {
            next = "FAILED";
            error = event.status();
        } else if ("CANCELLED".equals(next)) {
            next = "CANCELLED";
            error = event.stoppedByUser() ? "STOPPED_BY_USER" : "CANCELLED";
        } else if (!"COMPLETED".equals(next)) {
            next = "UNKNOWN";
            error = "UNKNOWN";
        }
        String attemptStatus = WAITING.contains(next) ? "SUSPENDED" : next;
        finishAttempt(event.runId(), attemptStatus, error);
        jdbc.update("UPDATE ai_chat_turn SET status=?,approval_task_id=?,question_id=?,last_error=?,"
                        + "active_run_id=?,updated_at=NOW(6),"
                        + "finished_at=CASE WHEN ? THEN NOW(6) ELSE NULL END,"
                        + "version=version+1 WHERE id=?",
                next, approval, question, error,
                TERMINAL.contains(next) ? null : event.runId(),
                TERMINAL.contains(next), turn.id());
        return findById(turn.id());
    }

    private Turn closeEndedWait(Turn turn, Wait wait) {
        if (wait != null && (!turn.userId().equals(wait.userId())
                || turn.waiting() && !matchesWait(turn, wait.kind(), wait.ref()))) return null;
        if (wait != null && AiChatContinuationService.INTERRUPTED.equals(wait.state())) {
            var fact = runFact(turn.sessionId(), turn.activeRunId());
            if (fact != null && !fact.finished()) return null;
            if (fact != null && !"WAITING_INPUT".equals(fact.status()) && !"FAILED".equals(fact.status())) {
                return applyRunEnd(new ChatRunEndedEvent(turn.sessionId(), turn.activeRunId(),
                        fact.status(), false, false));
            }
        }
        String reason = wait == null ? "WAITING_WITHOUT_CONTINUATION" : switch (wait.state()) {
            case AiChatContinuationService.EXPIRED -> "WAIT_EXPIRED";
            case AiChatContinuationService.CANCELLED -> "NO_ACTIVE_WAIT";
            default -> wait.state();
        };
        String terminal;
        if (wait != null && wait.childAsk() && AiChatContinuationService.EXPIRED.equals(wait.state())) {
            var fact = runFact(turn.sessionId(), turn.activeRunId());
            if (fact == null || !fact.finished() || !"FAILED".equals(fact.status())) return null;
            terminal = "FAILED";
        } else if (wait != null && wait.mainAsk() && AiChatContinuationService.EXPIRED.equals(wait.state())) {
            var fact = runFact(turn.sessionId(), turn.activeRunId());
            // A historical wait can predate snapshots. Otherwise defer to the exact repaired outcome.
            if (fact != null && (!fact.finished() || "WAITING_INPUT".equals(fact.status()))) return null;
            if (fact != null && !"CANCELLED".equals(fact.status())) {
                return applyRunEnd(turn, new ChatRunEndedEvent(turn.sessionId(), turn.activeRunId(),
                        fact.status(), false, false));
            }
            terminal = "CANCELLED";
        } else if (wait != null && "QUESTION".equals(wait.kind()) && "delegateTask".equals(wait.tool())) {
            terminal = "FAILED";
        } else {
            terminal = "WAIT_EXPIRED".equals(reason) || "NO_ACTIVE_WAIT".equals(reason) ? "CANCELLED" : "FAILED";
        }
        finishAttempt(turn.activeRunId(), terminal, reason);
        finishTurn(turn.id(), terminal, reason);
        return findById(turn.id());
    }

    private void finishAttempt(String runId, String status, String error) {
        if (runId == null || runId.isBlank()) return;
        jdbc.update("UPDATE ai_chat_run_attempt SET status=?,last_error=?,finished_at="
                        + ("SUSPENDED".equals(status) ? "NULL" : "NOW(6)") + " WHERE run_id=?",
                status, error, runId);
    }

    private void finishTurn(String turnId, String status, String error) {
        jdbc.update("UPDATE ai_chat_turn SET status=?,active_run_id=NULL,approval_task_id=NULL,"
                        + "question_id=NULL,last_error=?,updated_at=NOW(6),finished_at=NOW(6),"
                        + "version=version+1 WHERE id=?",
                status, error, turnId);
    }

    private Turn latestForUpdate(String sessionId) {
        return jdbc.query("SELECT * FROM ai_chat_turn WHERE session_id=? "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1 FOR UPDATE",
                (rs, n) -> map(rs), sessionId).stream().findFirst().orElse(null);
    }

    private Turn findByRunForUpdate(String runId) {
        return jdbc.query("SELECT * FROM ai_chat_turn WHERE active_run_id=? "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1 FOR UPDATE",
                (rs, n) -> map(rs), runId).stream().findFirst().orElse(null);
    }

    private Turn findById(String id) {
        return jdbc.query("SELECT * FROM ai_chat_turn WHERE id=?",
                (rs, n) -> map(rs), id).stream().findFirst().orElse(null);
    }

    private Turn findByIdForUpdate(String id) {
        return jdbc.query("SELECT * FROM ai_chat_turn WHERE id=? FOR UPDATE",
                (rs, n) -> map(rs), id).stream().findFirst().orElse(null);
    }

    private Wait waitForRun(String sessionId, String runId) {
        return jdbc.query("""
                        SELECT wait_kind,wait_ref,state,loop_kind,pending_tool_name,user_id FROM ai_chat_continuation
                        WHERE session_id=? AND suspended_run_id=?
                        ORDER BY CASE WHEN state IN ('WAITING','READY','RESUMING') THEN 0
                                      WHEN state='RESUMED' THEN 1 ELSE 2 END, created_at DESC
                        LIMIT 1
                        """,
                (rs, n) -> new Wait(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getLong(6)), sessionId, runId)
                .stream().findFirst().orElse(null);
    }

    private RunFact runFact(String sessionId, String runId) {
        return jdbc.query("SELECT status,finished FROM ai_chat_run_snapshot WHERE session_id=? AND run_id=?",
                (rs, n) -> new RunFact(rs.getString(1), rs.getBoolean(2)), sessionId, runId)
                .stream().findFirst().orElse(null);
    }

    void publish(Turn turn) {
        if (turn == null || events == null) return;
        try {
            events.publishEvent(ChatTurnChangedEvent.of(turn));
        } catch (RuntimeException failure) {
            log.warn("CHAT_TURN_EVENT_FAILED turn={} exception={}", turn.id(),
                    failure.getClass().getSimpleName());
        }
    }

    private static Turn map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Turn(rs.getString("id"), rs.getString("session_id"), rs.getLong("user_id"),
                rs.getString("status"), rs.getString("active_run_id"),
                rs.getString("approval_task_id"), rs.getString("question_id"),
                rs.getString("last_error"), local(rs.getTimestamp("created_at")),
                local(rs.getTimestamp("updated_at")), local(rs.getTimestamp("finished_at")));
    }

    private static Attempt mapAttempt(java.sql.ResultSet rs) throws java.sql.SQLException {
        long message = rs.getLong("assistant_message_id");
        Long assistantMessageId = rs.wasNull() ? null : message;
        return new Attempt(rs.getString("run_id"), rs.getString("turn_id"),
                rs.getString("session_id"), rs.getInt("attempt_no"), rs.getString("status"),
                assistantMessageId, rs.getString("last_error"),
                local(rs.getTimestamp("started_at")), local(rs.getTimestamp("finished_at")));
    }

    private static LocalDateTime local(Timestamp value) {
        return value == null ? null : value.toLocalDateTime();
    }

    private record Wait(String kind, String ref, String state, String loop, String tool, Long userId) {
        boolean childAsk() { return AiChatContinuationService.childAsk(loop, kind, tool); }
        boolean mainAsk() { return AiChatContinuationService.mainAsk(loop, kind, tool); }

        boolean active() {
            return switch (state) {
                case AiChatContinuationService.WAITING, AiChatContinuationService.READY,
                        AiChatContinuationService.RESUMING -> true;
                default -> false;
            };
        }
    }
    private record RunFact(String status, boolean finished) { }
}
