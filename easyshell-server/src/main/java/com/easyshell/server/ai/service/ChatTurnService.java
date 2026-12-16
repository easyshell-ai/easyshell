package com.easyshell.server.ai.service;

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

    /** A review must never supersede an existing attempt, even if a wait was published late. */
    void startFollowUp(String sessionId, Long actor, String runId) {
        Turn started = transaction.execute(status -> {
            Turn current = latestForUpdate(sessionId);
            if (current != null && !current.terminal() || !jdbc.queryForList("""
                    SELECT id FROM ai_chat_continuation
                    WHERE session_id=? AND state IN ('WAITING','READY','RESUMING') LIMIT 1
                    """, String.class, sessionId).isEmpty()) {
                throw new com.easyshell.server.common.exception.BusinessException(409, "Session is no longer idle");
            }
            var turn = insertRunningTurn(sessionId, actor, runId, null, null);
            jdbc.update("""
                    INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,started_at)
                    VALUES(?,?,?,1,'RUNNING',NOW(6))
                    """, runId, turn.id(), sessionId);
            return turn;
        });
        publish(started);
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
                    // A new user message owns a new turn; the previous wait is cancelled and
                    // is never silently answered.
                    cancelOpenAttempts(current.id(), "SUPERSEDED");
                    jdbc.update("UPDATE ai_chat_turn SET status='CANCELLED',active_run_id=NULL,"
                                    + "approval_task_id=NULL,question_id=NULL,last_error='SUPERSEDED',"
                                    + "updated_at=NOW(6),finished_at=NOW(6),version=version+1 WHERE id=?",
                            current.id());
                    current = null;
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
                        AND (c.state='RESUMED' OR (c.state IN ('WAITING','READY','RESUMING')
                            AND c.wait_ref=CASE
                                WHEN c.wait_kind='RISK_CONFIRMATION' AND t.status='WAITING_APPROVAL'
                                    THEN t.approval_task_id
                                WHEN c.wait_kind<>'RISK_CONFIRMATION' AND t.status='WAITING_QUESTION'
                                    THEN t.question_id
                            END))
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
            if (wait != null && wait.active()) {
                boolean risk = "RISK_CONFIRMATION".equals(wait.kind());
                String waiting = risk ? "WAITING_APPROVAL" : "WAITING_QUESTION";
                String approval = risk ? wait.ref() : null;
                String question = risk ? null : wait.ref();
                if (waiting.equals(locked.status()) && Objects.equals(approval, locked.approvalTaskId())
                        && Objects.equals(question, locked.questionId())) return null;
                jdbc.update("UPDATE ai_chat_turn SET status=?,approval_task_id=?,question_id=?,"
                                + "updated_at=NOW(6),version=version+1 WHERE id=?",
                        waiting, approval, question, locked.id());
                return findById(locked.id());
            }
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
        } else if ("FAILED".equals(next) || "UNKNOWN".equals(next)
                || "INTERRUPTED".equals(next)) {
            next = "FAILED";
            error = event.status();
        } else if ("CANCELLED".equals(next)) {
            next = "CANCELLED";
            error = event.stoppedByUser() ? "STOPPED_BY_USER" : "CANCELLED";
        } else {
            next = "COMPLETED";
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
        String reason = wait == null ? "WAITING_WITHOUT_CONTINUATION" : switch (wait.state()) {
            case AiChatContinuationService.EXPIRED -> "WAIT_EXPIRED";
            case AiChatContinuationService.CANCELLED -> "NO_ACTIVE_WAIT";
            default -> wait.state();
        };
        String terminal = "WAIT_EXPIRED".equals(reason) || "NO_ACTIVE_WAIT".equals(reason) ? "CANCELLED" : "FAILED";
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

    private void cancelOpenAttempts(String turnId, String error) {
        jdbc.update("UPDATE ai_chat_run_attempt SET status='CANCELLED',last_error=?,finished_at=NOW(6) "
                + "WHERE turn_id=? AND finished_at IS NULL", error, turnId);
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
                        SELECT wait_kind,wait_ref,state FROM ai_chat_continuation
                        WHERE session_id=? AND suspended_run_id=?
                        ORDER BY CASE WHEN state IN ('WAITING','READY','RESUMING') THEN 0
                                      WHEN state='RESUMED' THEN 1 ELSE 2 END, created_at DESC
                        LIMIT 1
                        """,
                (rs, n) -> new Wait(rs.getString(1), rs.getString(2), rs.getString(3)), sessionId, runId)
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

    private record Wait(String kind, String ref, String state) {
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
