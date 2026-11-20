package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** Persistent, recoverable structured questions; answers are atomic and only active users can decide. */
@Service
public class AiChatQuestionService {
    /** A safety valve for a blocked tool thread, not a UX deadline. */
    static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    static final int MAX_SCOPE_SESSIONS = 1000;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final LiteUserAccess users;
    private final AiSessionAccess access;
    private final AuditLogService audit;
    private final SensitiveDataFilter filter;
    private final QuestionWaiter waiter;
    private final TransactionTemplate transaction;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatNotificationService notifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiChatRuns runs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiChatContinuationService continuations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ContinuationResumer continuationResumer;

    public AiChatQuestionService(JdbcTemplate jdbc, ObjectMapper json, LiteUserAccess users,
            AiSessionAccess access, AuditLogService audit, SensitiveDataFilter filter,
            QuestionWaiter waiter, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.json = json;
        this.users = users;
        this.access = access;
        this.audit = audit;
        this.filter = filter;
        this.waiter = waiter;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record QuestionView(String id, String sessionId, String runId, String question,
                               List<String> options, boolean multiple, boolean allowText, boolean allowSkip,
                               String state, long version, String createdAt, String expiresAt,
                               List<String> answerValues, String answerText, Long resolvedBy) {}
    public record AnswerRequest(String action, List<String> values, String text, long expectedVersion) {}
    public record AnswerResult(QuestionView question, String resumedRunId, boolean suspended) {}
    public record Pending(String questionId, String sessionId, String runId,
                          LocalDateTime expiresAt) {}
    private record Row(String id, String sessionId, String runId, String question, String schemaJson,
                       String state, long version, LocalDateTime createdAt, LocalDateTime expiresAt,
                       String answerJson, Long resolvedBy) {}

    /** Called by askUser. Creates the question, then waits outside any database transaction. */
    public String ask(AiToolContext context, String question, List<String> options, Boolean multiple,
                      Boolean allowText, Boolean allowSkip, Integer timeoutSeconds) {
        Objects.requireNonNull(context);
        users.requireActive(context.userId());
        String text = filter.filter(question == null ? "" : question.trim());
        if (text.isEmpty() || text.length() > 2000) throw new BusinessException(400, "QUESTION_TEXT_INVALID");
        List<String> normalized = normalizeOptions(options);
        boolean suspending = continuations != null && continuations.suspendEnabled();
        int timeout = suspending
                ? timeoutSeconds == null ? (int) continuations.defaultQuestionTtl().toSeconds()
                    : Math.max(60, (int) Math.min(continuations.defaultQuestionTtl().toSeconds(), timeoutSeconds))
                : timeoutSeconds == null ? DEFAULT_TIMEOUT_SECONDS
                    : Math.max(60, Math.min(3600, timeoutSeconds));
        String id = UUID.randomUUID().toString();
        String runId = activeRun(context.sessionId());
        ObjectNode schema = json.createObjectNode();
        ArrayNode optionArray = schema.putArray("options");
        normalized.forEach(optionArray::add);
        schema.put("multiple", Boolean.TRUE.equals(multiple));
        schema.put("allowText", allowText == null || allowText);
        schema.put("allowSkip", Boolean.TRUE.equals(allowSkip));
        LocalDateTime expiresAt = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(timeout);
        transaction.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,"
                            + "state,request_version,created_at,expires_at) VALUES(?,?,?,?,?,?,'PENDING',1,NOW(6),?)",
                    id, context.sessionId(), runId, "ASK", text, schema.toString(), expiresAt);
            audit.logSync(context.userId(), users.requireActive(context.userId()).getUsername(),
                    "AI_CHAT_QUESTION_ASK", "ai_chat_question", id, "session=" + context.sessionId(),
                    context.sourceIp(), "success");
        });
        if (notifications != null) notifications.questionPending(context.userId(), context.sessionId(), runId, id, text);
        if (suspending) {
            ObjectNode waiting = json.createObjectNode();
            waiting.put("status", "WAITING_INPUT");
            waiting.put("questionId", id);
            return waiting.toString();
        }
        var run = com.easyshell.server.ai.orchestrator.OrchestrationRun.current();
        long deadline = System.nanoTime() + Duration.ofSeconds(timeout).toNanos();
        QuestionWaiter.Outcome outcome = null;
        while (System.nanoTime() < deadline) {
            if (run != null && run.isCancelled()) {
                resolve(id, "CANCELLED", null, null);
                return result("CANCELLED", id, null);
            }
            var next = waiter.await(id, Duration.ofSeconds(1));
            if (next.status() != QuestionWaiter.Status.TIMEOUT) { outcome = next; break; }
        }
        if (outcome == null) {
            resolve(id, "EXPIRED", null, null);
            return result("TIMEOUT", id, null);
        }
        if (outcome.status() == QuestionWaiter.Status.EXPIRED) {
            resolve(id, "EXPIRED", null, null);
            return result("EXPIRED", id, null);
        }
        return result(outcome.status().name(), id, outcome.answerJson());
    }

    public boolean isWaitingResult(String toolName, String result) {
        if (!"askUser".equals(toolName) || result == null || result.isBlank()) return false;
        try {
            JsonNode node = json.readTree(result);
            return "WAITING_INPUT".equals(node.path("status").asText());
        } catch (Exception invalid) {
            return false;
        }
    }

    /** Only the trusted askUser tool can suspend, and only for a PENDING row of this session/run. */
    public String waitingQuestionId(AiToolContext context, String toolName, String result) {
        if (context == null || !isWaitingResult(toolName, result)) return null;
        try {
            String id = json.readTree(result).path("questionId").asText(null);
            Pending pending = pendingQuestion(context, id);
            return pending == null ? null : pending.questionId();
        } catch (Exception invalid) {
            return null;
        }
    }

    /** Blocking fallback for loops that cannot suspend (sub-agent, planner, feature disabled). */
    public String awaitCreated(AiToolContext context, String toolName, String result) {
        if (!isWaitingResult(toolName, result)) return result;
        String id;
        try {
            id = json.readTree(result).path("questionId").asText(null);
        } catch (Exception invalid) {
            return result("EXPIRED", null, null);
        }
        if (id == null) return result("EXPIRED", null, null);
        var row = pendingRow(id);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(
                row == null ? 60 : Math.max(1, Duration.between(LocalDateTime.now(ZoneOffset.UTC),
                        row.expiresAt()).toSeconds()));
        var run = com.easyshell.server.ai.orchestrator.OrchestrationRun.current();
        while (System.nanoTime() < deadline) {
            if (run != null && run.isCancelled()) {
                resolve(id, "CANCELLED", null, null);
                return result("CANCELLED", id, null);
            }
            var next = waiter.await(id, Duration.ofSeconds(1));
            if (next.status() != QuestionWaiter.Status.TIMEOUT) {
                if (next.status() == QuestionWaiter.Status.EXPIRED) {
                    resolve(id, "EXPIRED", null, null);
                    return result("EXPIRED", id, null);
                }
                return result(next.status().name(), id, next.answerJson());
            }
        }
        resolve(id, "EXPIRED", null, null);
        return result("TIMEOUT", id, null);
    }

    private Pending pendingRow(String id) {
        List<Pending> rows = jdbc.query("SELECT id,session_id,run_id,expires_at FROM ai_chat_question WHERE id=?",
                (rs, n) -> new Pending(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getTimestamp(4).toLocalDateTime()), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Trusted-origin gate for a suspension: the referenced question must still belong to this run and session. */
    public Pending pendingQuestion(AiToolContext context, String questionId) {
        if (continuations == null || questionId == null || questionId.isBlank()) return null;
        List<Pending> rows = jdbc.query("SELECT id,session_id,run_id,expires_at FROM ai_chat_question "
                        + "WHERE id=? AND state='PENDING' AND session_id=?",
                (rs, n) -> new Pending(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getTimestamp(4).toLocalDateTime()), questionId, context.sessionId());
        if (rows.isEmpty()) return null;
        Pending pending = rows.get(0);
        if (pending.expiresAt().isBefore(LocalDateTime.now(ZoneOffset.UTC))) return null;
        String active = activeRun(context.sessionId());
        if (pending.runId() != null && active != null && !pending.runId().equals(active)) return null;
        return pending;
    }

    /** A restart loses every in-memory waiter, so no persisted PENDING question can still be answered. */
    @EventListener(ApplicationReadyEvent.class)
    public void cancelOrphanedPending() {
        if (continuations != null) {
            continuations.interruptResuming();
            continuations.expireDue();
        }
        List<String> ids = jdbc.query(continuations == null
                        ? "SELECT id FROM ai_chat_question WHERE state='PENDING'"
                        : "SELECT q.id FROM ai_chat_question q WHERE q.state='PENDING' AND NOT EXISTS ("
                            + "SELECT 1 FROM ai_chat_continuation c WHERE c.wait_ref=q.id "
                            + "AND c.state IN ('WAITING','READY','RESUMING'))",
                (rs, n) -> rs.getString(1));
        if (ids.isEmpty()) return;
        jdbc.update(continuations == null
                ? "UPDATE ai_chat_question SET state='CANCELLED',resolved_at=NOW(6) WHERE state='PENDING'"
                : "UPDATE ai_chat_question SET state='CANCELLED',resolved_at=NOW(6) WHERE state='PENDING' "
                    + "AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation c WHERE c.wait_ref=ai_chat_question.id "
                    + "AND c.state IN ('WAITING','READY','RESUMING'))");
        if (notifications != null) ids.forEach(notifications::resolveRequest);
    }

    public AnswerResult answer(String questionId, AnswerRequest request, Long userId, String sourceIp) {
        users.requireActive(userId);
        if (request == null || request.expectedVersion() < 1) throw new BusinessException(400, "QUESTION_VERSION_REQUIRED");
        record Decided(QuestionView view, String continuationId) { }
        Decided decided = transaction.execute(status -> {
            Row row = locked(questionId);
            access.requireReadable(row.sessionId(), userId);
            if (!"PENDING".equals(row.state())) throw new BusinessException(409, "QUESTION_ALREADY_DECIDED");
            if (row.expiresAt().isBefore(LocalDateTime.now(ZoneOffset.UTC))) {
                throw new BusinessException(409, "QUESTION_EXPIRED");
            }
            if (row.version() != request.expectedVersion()) throw new BusinessException(409, "QUESTION_VERSION_CONFLICT");
            AiChatContinuationService.Row continuation = continuations == null ? null
                    : continuations.lockedByWaitRef(questionId);
            if (continuation != null) {
                if (!"WAITING".equals(continuation.state()))
                    throw new BusinessException(409, "QUESTION_RUN_ENDED");
            } else if (runs != null && row.runId() != null && !runs.isActive(row.runId())) {
                throw new BusinessException(409, "QUESTION_RUN_ENDED");
            }
            String action = request.action() == null || request.action().isBlank()
                    ? (request.values() == null && (request.text() == null || request.text().isBlank()) ? "REJECT" : "ANSWER")
                    : request.action().toUpperCase(Locale.ROOT);
            String state;
            ObjectNode answer = json.createObjectNode();
            if ("ANSWER".equals(action)) {
                validateAnswer(row, request.values(), request.text());
                state = "ANSWERED";
                ArrayNode values = answer.putArray("values");
                (request.values() == null ? List.<String>of() : request.values()).forEach(values::add);
                answer.put("text", request.text() == null ? "" : filter.filter(request.text()));
            } else if ("SKIP".equals(action)) {
                if (!schema(row).path("allowSkip").asBoolean(false)) throw new BusinessException(400, "QUESTION_SKIP_NOT_ALLOWED");
                state = "SKIPPED";
            } else if ("REJECT".equals(action)) {
                state = "REJECTED";
            } else {
                throw new BusinessException(400, "QUESTION_ACTION_INVALID");
            }
            String answerJson = state.equals("ANSWERED") ? answer.toString() : null;
            int updated = jdbc.update("UPDATE ai_chat_question SET state=?,answer_json=?,resolved_at=NOW(6),"
                            + "resolved_by=? WHERE id=? AND state='PENDING' AND request_version=?",
                    state, answerJson, userId, questionId, row.version());
            if (updated != 1) throw new BusinessException(409, "QUESTION_ALREADY_DECIDED");
            if (continuation != null) {
                String forModel = "REPEATED_CALL".equals(continuation.waitKind())
                        ? (answerJson == null ? "{}" : answerJson) : result(state, questionId, answerJson);
                if (continuations.markReady(questionId, forModel) == null)
                    throw new BusinessException(409, "QUESTION_ALREADY_DECIDED");
            }
            String username = users.requireActive(userId).getUsername();
            audit.logSync(userId, username, "AI_CHAT_QUESTION_" + state, "ai_chat_question", questionId,
                    "session=" + row.sessionId(), sourceIp, "success");
            notifyAfterCommit(questionId, new QuestionWaiter.Outcome(
                    QuestionWaiter.Status.valueOf(state), answerJson));
            return new Decided(view(locked(questionId)), continuation == null ? null : continuation.id());
        });
        String resumedRunId = decided.continuationId() != null && continuationResumer != null
                ? continuationResumer.tryResume(decided.continuationId()) : null;
        return new AnswerResult(decided.view(), resumedRunId, decided.continuationId() != null);
    }

    public List<QuestionView> list(String sessionId, Long userId, boolean includeDescendants) {
        access.requireReadable(sessionId, userId);
        LinkedHashSet<String> scope = resolveScope(sessionId, includeDescendants);
        String placeholders = String.join(",", Collections.nCopies(scope.size(), "?"));
        Object[] ids = scope.toArray();
        List<Object> args = new ArrayList<>(scope);
        jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6) WHERE state='PENDING' "
                + "AND expires_at<=NOW(6) AND session_id IN (" + placeholders + ")", ids);
        return jdbc.query("SELECT * FROM ai_chat_question WHERE state='PENDING' AND session_id IN (" + placeholders + ") "
                        + "ORDER BY created_at ASC", (rs, n) -> view(row(rs)), ids);
    }

    public List<QuestionView> history(String sessionId, Long userId, boolean includeDescendants) {
        access.requireReadable(sessionId, userId);
        LinkedHashSet<String> scope = resolveScope(sessionId, includeDescendants);
        String placeholders = String.join(",", Collections.nCopies(scope.size(), "?"));
        Object[] ids = scope.toArray();
        jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6) WHERE state='PENDING' "
                + "AND expires_at<=NOW(6) AND session_id IN (" + placeholders + ")", ids);
        return jdbc.query("SELECT * FROM ai_chat_question WHERE state<>'PENDING' AND session_id IN ("
                        + placeholders + ") ORDER BY created_at ASC LIMIT 200",
                (rs, n) -> view(row(rs)), ids);
    }

    @Scheduled(fixedDelay = 15000)
    public void expirePending() {
        List<Row> expired = jdbc.query("SELECT * FROM ai_chat_question WHERE state='PENDING' "
                + "AND expires_at<=NOW(6) ORDER BY expires_at LIMIT 100", (rs, n) -> row(rs));
        for (Row row : expired) {
            if (resolve(row.id(), "EXPIRED", null, null)) {
                waiter.complete(row.id(), new QuestionWaiter.Outcome(QuestionWaiter.Status.EXPIRED, null));
                if (continuations != null) continuations.markExpiredByWaitRef(row.id());
                if (notifications != null) notifications.resolveRequest(row.id());
            }
        }
    }

    private boolean resolve(String id, String state, String answerJson, Long userId) {
        Boolean changed = transaction.execute(status -> jdbc.update(
                "UPDATE ai_chat_question SET state=?,answer_json=?,resolved_at=NOW(6),resolved_by=? "
                        + "WHERE id=? AND state='PENDING'", state, answerJson, userId, id) == 1);
        return Boolean.TRUE.equals(changed);
    }

    private Row locked(String id) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_question WHERE id=? FOR UPDATE", (rs, n) -> row(rs), id);
        if (rows.isEmpty()) throw new BusinessException(404, "QUESTION_NOT_FOUND");
        return rows.get(0);
    }

    private Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getString("id"), rs.getString("session_id"), rs.getString("run_id"),
                rs.getString("question_text"), rs.getString("schema_json"), rs.getString("state"),
                rs.getLong("request_version"), rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("expires_at").toLocalDateTime(), rs.getString("answer_json"),
                (Long) rs.getObject("resolved_by"));
    }

    private QuestionView view(Row row) {
        JsonNode schema = schema(row);
        List<String> options = new ArrayList<>();
        schema.path("options").forEach(node -> { if (node.isTextual()) options.add(node.asText()); });
        List<String> answerValues = new ArrayList<>();
        String answerText = null;
        if (row.answerJson() != null) {
            try {
                JsonNode answer = json.readTree(row.answerJson());
                answer.path("values").forEach(node -> { if (node.isTextual()) answerValues.add(node.asText()); });
                answerText = answer.path("text").isTextual() ? answer.path("text").asText() : null;
            } catch (Exception ignored) { /* corrupt answer is shown as missing */ }
        }
        return new QuestionView(row.id(), row.sessionId(), row.runId(), row.question(), options,
                schema.path("multiple").asBoolean(false), schema.path("allowText").asBoolean(true),
                schema.path("allowSkip").asBoolean(false), row.state(), row.version(),
                row.createdAt().toString(), row.expiresAt().toString(), answerValues, answerText, row.resolvedBy());
    }

    private JsonNode schema(Row row) {
        try { return json.readTree(row.schemaJson()); }
        catch (Exception invalid) { return json.createObjectNode(); }
    }

    private void validateAnswer(Row row, List<String> values, String text) {
        JsonNode schema = schema(row);
        List<String> options = new ArrayList<>();
        schema.path("options").forEach(node -> { if (node.isTextual()) options.add(node.asText()); });
        List<String> selected = values == null ? List.of() : values;
        if (!schema.path("multiple").asBoolean(false) && selected.size() > 1)
            throw new BusinessException(400, "QUESTION_SINGLE_SELECTION");
        for (String value : selected) if (!options.contains(value))
            throw new BusinessException(400, "QUESTION_OPTION_INVALID");
        String freeText = text == null ? "" : text.trim();
        if (!schema.path("allowText").asBoolean(true) && !freeText.isEmpty())
            throw new BusinessException(400, "QUESTION_TEXT_NOT_ALLOWED");
        if (selected.isEmpty() && freeText.isEmpty()) throw new BusinessException(400, "QUESTION_ANSWER_REQUIRED");
        if (freeText.length() > 4000) throw new BusinessException(400, "QUESTION_TEXT_TOO_LONG");
    }

    private List<String> normalizeOptions(List<String> options) {
        if (options == null) return List.of();
        if (options.size() > 10) throw new BusinessException(400, "QUESTION_TOO_MANY_OPTIONS");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String option : options) {
            String value = filter.filter(option == null ? "" : option.trim());
            if (value.isEmpty() || value.length() > 200) throw new BusinessException(400, "QUESTION_OPTION_INVALID");
            result.add(value);
        }
        return List.copyOf(result);
    }

    private String activeRun(String sessionId) {
        List<String> rows = jdbc.query("SELECT run_id FROM ai_chat_run_snapshot WHERE session_id=? AND finished=FALSE "
                + "ORDER BY created_at DESC LIMIT 1", (rs, n) -> rs.getString(1), sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private LinkedHashSet<String> resolveScope(String sessionId, boolean includeDescendants) {
        LinkedHashSet<String> scope = new LinkedHashSet<>();
        scope.add(sessionId);
        if (!includeDescendants) return scope;
        List<String> frontier = List.of(sessionId);
        while (!frontier.isEmpty()) {
            List<String> next = new ArrayList<>();
            for (int start = 0; start < frontier.size(); start += 500) {
                List<String> batch = frontier.subList(start, Math.min(frontier.size(), start + 500));
                String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
                List<String> children = jdbc.query("SELECT id FROM ai_chat_session WHERE parent_session_id IN ("
                        + placeholders + ")", (rs, n) -> rs.getString(1), batch.toArray());
                for (String id : children) if (id != null && scope.add(id)) next.add(id);
            }
            if (scope.size() > MAX_SCOPE_SESSIONS + 1) throw new BusinessException(400, "QUESTION_SCOPE_TOO_LARGE");
            frontier = next;
        }
        return scope;
    }

    private String result(String state, String id, String answerJson) {
        ObjectNode result = json.createObjectNode();
        result.put("status", state);
        result.put("questionId", id);
        if (answerJson != null) {
            try { result.set("answer", json.readTree(answerJson)); }
            catch (Exception ignored) { result.putNull("answer"); }
        }
        return result.toString();
    }

    private void notifyAfterCommit(String id, QuestionWaiter.Outcome outcome) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    waiter.complete(id, outcome);
                    if (notifications != null) notifications.resolveRequest(id);
                }
            });
        } else {
            waiter.complete(id, outcome);
            if (notifications != null) notifications.resolveRequest(id);
        }
    }
}
