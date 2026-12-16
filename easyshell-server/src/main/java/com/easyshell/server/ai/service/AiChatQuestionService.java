package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.extension.ExtensionService;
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
import java.time.LocalDateTime;
import java.util.*;

/** Persistent, recoverable structured questions; answers are atomic and only active users can decide. */
@Service
public class AiChatQuestionService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiChatQuestionService.class);
    public static final String MCP_APPROVAL = "MCP_APPROVAL";
    private static final String APPROVE_LOOKUP = "Approve this one lookup";
    private static final int MCP_BATCH = 25;
    private String mcpCursor = "";
    /** A safety valve for a blocked tool thread, not a UX deadline. */
    static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    static final int MAX_SCOPE_SESSIONS = 1000;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final LiteUserAccess users;
    private final AiSessionAccess access;
    private final AuditLogService audit;
    private final SensitiveDataFilter filter;
    private final TransactionTemplate transaction;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatNotificationService notifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiChatRuns runs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiChatContinuationService continuations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ContinuationResumer continuationResumer;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatTurnService chatTurns;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private McpAutoApprovalPreference mcpAutoApproval;

    public AiChatQuestionService(JdbcTemplate jdbc, ObjectMapper json, LiteUserAccess users,
            AiSessionAccess access, AuditLogService audit, SensitiveDataFilter filter,
            PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.json = json;
        this.users = users;
        this.access = access;
        this.audit = audit;
        this.filter = filter;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record QuestionView(String id, String sessionId, String runId, String question,
                               List<String> options, boolean multiple, boolean allowText, boolean allowSkip,
                               String state, long version, String createdAt, String expiresAt,
                               List<String> answerValues, String answerText, Long resolvedBy, String requestType,
                               boolean automaticallyApproved) {}
    public record AnswerRequest(String action, List<String> values, String text, long expectedVersion) {}
    public record AnswerResult(QuestionView question, String resumedRunId, boolean suspended) {}
    public record Pending(String questionId, String sessionId, String runId,
                          LocalDateTime expiresAt) {}
    private record Row(String id, String sessionId, String runId, String question, String schemaJson,
                       String state, long version, LocalDateTime createdAt, LocalDateTime expiresAt,
                       String answerJson, Long resolvedBy, String requestType, Long requestedBy) {}

    /** An absent or malformed answer must not be mistaken for a manual decision. */
    public static boolean approvedLookupAnswer(JsonNode answer) {
        return answer != null && answer.path("values").isArray() && answer.path("values").size() == 1
                && APPROVE_LOOKUP.equals(answer.path("values").path(0).textValue())
                && "".equals(answer.path("text").textValue());
    }

    /** A local intent only. The question and frozen invocation commit together before either is visible. */
    public String requestMcpApproval(AiToolContext context, String runId, String callId, ExtensionService.ChatLookup lookup,
                                     ExtensionService extensions) {
        if (continuations == null) throw new BusinessException(409, "MCP_APPROVAL_UNAVAILABLE");
        access.requireReadable(context.sessionId(), context.userId());
        if (runId == null || !runId.equals(activeRun(context.sessionId()))) {
            throw new BusinessException(409, "QUESTION_RUN_ENDED");
        }
        String id = UUID.randomUUID().toString();
        LocalDateTime expiresAt = StorageTime.now().plus(continuations.defaultQuestionTtl());
        String text = "Approve one public read-only MCP lookup?\nTool: " + lookup.toolName()
                + "\nEndpoint: " + lookup.endpoint() + "\nRevision: " + lookup.revision()
                + "\nTool digest: " + lookup.digest() + "\nArguments: none";
        ObjectNode schema = json.createObjectNode();
        schema.putArray("options").add(APPROVE_LOOKUP);
        schema.put("allowText", false);
        transaction.executeWithoutResult(status -> {
            extensions.stageChatLookup(context, lookup, id, runId, callId, expiresAt);
            String consent = mcpAutoApproval == null ? null : mcpAutoApproval.consent(context.userId(), context.sessionId());
            if (consent != null) schema.put("mcpAutoConsent", consent);
            jdbc.update("INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,"
                            + "state,request_version,created_at,expires_at,requested_by) VALUES(?,?,?,?,?,?,'PENDING',1,?,?,?)",
                    id, context.sessionId(), runId, MCP_APPROVAL, text, schema.toString(), StorageTime.now(),
                    expiresAt, context.userId());
            audit.logSync(context.userId(), users.requireActive(context.userId()).getUsername(),
                    "AI_CHAT_QUESTION_MCP_APPROVAL", "ai_chat_question", id, "session=" + context.sessionId(),
                    context.sourceIp(), "success");
        });
        return id;
    }

    /** Publish only after the durable continuation exists; session polling also uses this gate. */
    public void notifyMcpApproval(AiToolContext context, String questionId) {
        if (notifications == null) return;
        jdbc.query("SELECT q.* FROM ai_chat_question q WHERE q.id=? AND q.session_id=? AND q.requested_by=? "
                        + "AND q.request_type='MCP_APPROVAL' AND q.state='PENDING' AND " + MCP_WAITING,
                (rs, n) -> row(rs), questionId, context.sessionId(), context.userId())
                .forEach(q -> notifications.questionPending(context.userId(), q.sessionId(), q.runId(), q.id(), q.question()));
    }

    private static final String MCP_WAITING = """
            EXISTS (SELECT 1 FROM ai_chat_continuation c WHERE c.wait_ref=q.id AND c.user_id=q.requested_by
                AND c.session_id=q.session_id AND c.suspended_run_id=q.run_id AND c.wait_kind='QUESTION'
                AND c.loop_kind='MAIN' AND c.state='WAITING')
            """;

    /** Called by askUser. Creates the question, then waits outside any database transaction. */
    public String ask(AiToolContext context, String question, List<String> options, Boolean multiple,
                      Boolean allowText, Boolean allowSkip, Integer timeoutSeconds) {
        Objects.requireNonNull(context);
        users.requireActive(context.userId());
        String text = filter.filter(question == null ? "" : question.trim());
        if (text.isEmpty() || text.length() > 2000) throw new BusinessException(400, "QUESTION_TEXT_INVALID");
        List<String> normalized = normalizeOptions(options);
        int timeout = timeoutSeconds == null ? (int) continuations.defaultQuestionTtl().toSeconds()
                : Math.max(60, (int) Math.min(continuations.defaultQuestionTtl().toSeconds(), timeoutSeconds));
        String id = UUID.randomUUID().toString();
        String runId = activeRun(context.sessionId());
        ObjectNode schema = json.createObjectNode();
        ArrayNode optionArray = schema.putArray("options");
        normalized.forEach(optionArray::add);
        schema.put("multiple", Boolean.TRUE.equals(multiple));
        schema.put("allowText", allowText == null || allowText);
        schema.put("allowSkip", Boolean.TRUE.equals(allowSkip));
        LocalDateTime expiresAt = StorageTime.now().plusSeconds(timeout);
        // created_at is a display/order column and must share the JVM-local convention used by
        // ai_chat_message. Expiry uses the same storage clock.
        LocalDateTime createdAt = StorageTime.now();
        transaction.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,"
                            + "state,request_version,created_at,expires_at,requested_by) VALUES(?,?,?,?,?,?,'PENDING',1,?,?,?)",
                    id, context.sessionId(), runId, "ASK", text, schema.toString(), createdAt, expiresAt, context.userId());
            audit.logSync(context.userId(), users.requireActive(context.userId()).getUsername(),
                    "AI_CHAT_QUESTION_ASK", "ai_chat_question", id, "session=" + context.sessionId(),
                    context.sourceIp(), "success");
        });
        if (notifications != null) notifications.questionPending(context.userId(), context.sessionId(), runId, id, text);
        ObjectNode waiting = json.createObjectNode();
        waiting.put("status", "WAITING_INPUT");
        waiting.put("questionId", id);
        return waiting.toString();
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
            Pending pending = pendingQuestion(context, id, false);
            return pending == null ? null : pending.questionId();
        } catch (Exception invalid) {
            return null;
        }
    }

    private Pending pendingRow(String id) {
        List<Pending> rows = jdbc.query("SELECT id,session_id,run_id,expires_at FROM ai_chat_question WHERE id=?",
                (rs, n) -> new Pending(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, LocalDateTime.class)), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Trusted-origin gate for a suspension: the referenced question must still belong to this run and session. */
    public Pending pendingQuestion(AiToolContext context, String questionId) {
        return pendingQuestion(context, questionId, true);
    }

    private Pending pendingQuestion(AiToolContext context, String questionId, boolean allowMcp) {
        if (continuations == null || questionId == null || questionId.isBlank()) return null;
        List<Pending> rows = jdbc.query("SELECT id,session_id,run_id,expires_at FROM ai_chat_question "
                        + "WHERE id=? AND state='PENDING' AND session_id=? "
                        + "AND (request_type<>'MCP_APPROVAL' OR (? AND requested_by=?))",
                (rs, n) -> new Pending(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, LocalDateTime.class)), questionId, context.sessionId(), allowMcp, context.userId());
        if (rows.isEmpty()) return null;
        Pending pending = rows.get(0);
        if (pending.expiresAt().isBefore(StorageTime.now())) return null;
        String active = activeRun(context.sessionId());
        if (pending.runId() != null && active != null && !pending.runId().equals(active)) return null;
        return pending;
    }

    /** A restart loses in-process waiters; durable continuations own their own recovery. */
    @EventListener(ApplicationReadyEvent.class)
    public void cancelOrphanedPending() {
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
        return answer(questionId, request, userId, sourceIp, false);
    }

    private AnswerResult answer(String questionId, AnswerRequest request, Long userId, String sourceIp, boolean automatic) {
        users.requireActive(userId);
        if (request == null || request.expectedVersion() < 1) throw new BusinessException(400, "QUESTION_VERSION_REQUIRED");
        record Decided(QuestionView view, String continuationId) { }
        Decided decided = transaction.execute(status -> {
            Pending pending = pendingRow(questionId);
            if (pending == null) throw new BusinessException(404, "QUESTION_NOT_FOUND");
            String scanTurn = access.lockDecisionTurn(pending.sessionId(), pending.runId(), userId);
            Row row = locked(questionId);
            if (!pending.sessionId().equals(row.sessionId()) || !Objects.equals(pending.runId(), row.runId())) {
                throw new BusinessException(409, "QUESTION_RUN_ENDED");
            }
            access.requireReadable(row.sessionId(), userId);
            boolean mcp = MCP_APPROVAL.equals(row.requestType());
            if (mcp && !Objects.equals(row.requestedBy(), userId)) throw new BusinessException(404, "QUESTION_NOT_FOUND");
            if (row.requestedBy() != null && !row.requestedBy().equals(userId)) {
                throw new BusinessException(403, "QUESTION_ACTOR_MISMATCH");
            }
            String consent = automatic ? schema(row).path("mcpAutoConsent").textValue() : null;
            if (!"PENDING".equals(row.state())) throw new BusinessException(409, "QUESTION_ALREADY_DECIDED");
            if (row.expiresAt().isBefore(StorageTime.now())) {
                throw new BusinessException(409, "QUESTION_EXPIRED");
            }
            if (row.version() != request.expectedVersion()) throw new BusinessException(409, "QUESTION_VERSION_CONFLICT");
            AiChatContinuationService.Row continuation = continuations == null ? null
                    : continuations.lockedByWaitRef(questionId);
            if (continuation != null) {
                if (!Objects.equals(continuation.userId(), userId)) {
                    throw new BusinessException(403, "QUESTION_ACTOR_MISMATCH");
                }
                if (!"WAITING".equals(continuation.state()) || continuation.successorRunId() != null
                        || !continuation.expiresAt().isAfter(StorageTime.now())
                        || !row.id().equals(continuation.waitRef()) || !row.sessionId().equals(continuation.sessionId())
                        || !Objects.equals(row.runId() == null ? "" : row.runId(), continuation.suspendedRunId())
                        || !("QUESTION".equals(continuation.waitKind()) || "REPEATED_CALL".equals(continuation.waitKind()))
                        || mcp && (!"QUESTION".equals(continuation.waitKind()) || !"MAIN".equals(continuation.loopKind()))) {
                    throw new BusinessException(409, "QUESTION_RUN_ENDED");
                }
                continuations.requireDecisionAttempt(scanTurn, continuation, userId);
            } else if (scanTurn != null || mcp || runs != null && row.runId() != null && !runs.isActive(row.runId())) {
                throw new BusinessException(409, "QUESTION_RUN_ENDED");
            }
            if (automatic && (!mcp || mcpAutoApproval == null || !currentMcpWait(row, continuation)
                    || !mcpAutoApproval.matches(userId, row.sessionId(), consent))) {
                throw new BusinessException(409, "MCP_AUTO_APPROVAL_NOT_ACTIVE");
            }
            String action = request.action() == null || request.action().isBlank()
                    ? (request.values() == null && (request.text() == null || request.text().isBlank()) ? "REJECT" : "ANSWER")
                    : request.action().toUpperCase(Locale.ROOT);
            String state;
            ObjectNode answer = json.createObjectNode();
            if (mcp && (request.action() == null || request.action().isBlank()
                    || (request.text() != null && !request.text().isEmpty())
                    || !("ANSWER".equals(action) && List.of(APPROVE_LOOKUP).equals(request.values())
                    || "REJECT".equals(action) && (request.values() == null || request.values().isEmpty())))) {
                throw new BusinessException(400, "MCP_APPROVAL_DECISION_INVALID");
            }
            if ("ANSWER".equals(action)) {
                if (mcp && !automatic && (mcpAutoApproval == null
                        || !mcpAutoApproval.ordinarySession(userId, row.sessionId(), true))) {
                    throw new BusinessException(409, "MCP_ORDINARY_SESSION_REQUIRED");
                }
                validateAnswer(row, request.values(), request.text());
                state = "ANSWERED";
                ArrayNode values = answer.putArray("values");
                (request.values() == null ? List.<String>of() : request.values()).forEach(values::add);
                answer.put("text", request.text() == null ? "" : filter.filter(request.text()));
                if (automatic) answer.put("mcpAutoConsent", consent);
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
                        ? (answerJson == null ? "{}" : answerJson) : result(state, questionId, mcp ? null : answerJson);
                if (continuations.markReady(questionId, forModel) == null)
                    throw new BusinessException(409, "QUESTION_ALREADY_DECIDED");
            }
            String username = users.requireActive(userId).getUsername();
            audit.logSync(userId, username, automatic ? "AI_MCP_AUTO_APPROVED" : "AI_CHAT_QUESTION_" + state,
                    "ai_chat_question", questionId,
                    "session=" + row.sessionId(), sourceIp, "success");
            notifyAfterCommit(questionId);
            return new Decided(view(locked(questionId)), continuation == null ? null : continuation.id());
        });
        String resumedRunId = decided.continuationId() != null && continuationResumer != null
                ? continuationResumer.tryResume(decided.continuationId()) : null;
        return new AnswerResult(decided.view(), resumedRunId, decided.continuationId() != null);
    }

    /** Automatic decisions can wait for the suspended attempt to be durably projected onto the turn. */
    private boolean currentMcpWait(Row row, AiChatContinuationService.Row wait) {
        if (wait == null || wait.answerJson() != null || wait.parentContinuationId() != null
                || !row.expiresAt().equals(wait.expiresAt()) || !row.expiresAt().isAfter(StorageTime.now())) return false;
        var callbacks = jdbc.query("""
                SELECT i.extension_id,i.tool_name,i.endpoint,i.revision,i.tool_digest FROM ai_mcp_invocation i
                JOIN ai_chat_turn t ON t.session_id=i.session_id AND t.active_run_id=i.run_id AND t.user_id=i.user_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.run_id=i.run_id AND a.session_id=i.session_id
                JOIN ai_chat_run_snapshot r ON r.run_id=i.run_id AND r.session_id=i.session_id
                WHERE i.id=? AND i.session_id=? AND i.run_id=? AND i.user_id=? AND i.tool_call_id=?
                  AND i.state='PENDING' AND i.approval_mode='EACH_CALL' AND i.expires_at=?
                  AND t.status='WAITING_QUESTION' AND t.question_id=i.id AND t.approval_task_id IS NULL
                  AND t.finished_at IS NULL AND a.status='SUSPENDED' AND a.finished_at IS NULL
                  AND r.status='WAITING_INPUT' AND r.finished=TRUE
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt n WHERE n.turn_id=t.id AND n.attempt_no>a.attempt_no)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_turn n WHERE n.session_id=t.session_id AND n.id<>t.id
                                  AND (n.finished_at IS NULL OR n.created_at>t.created_at
                                      OR (n.created_at=t.created_at AND n.id>t.id)))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation n WHERE n.session_id=t.session_id
                                  AND n.id<>? AND n.state IN ('WAITING','READY','RESUMING'))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot n WHERE n.session_id=r.session_id
                                  AND (n.run_order>r.run_order OR n.finished=FALSE))
                FOR UPDATE
                """, (rs, n) -> new ExtensionService.ChatLookup(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getLong(4), rs.getString(5)).callbackName(), row.id(), row.sessionId(), row.runId(),
                row.requestedBy(), wait.pendingToolCallId(), row.expiresAt(), wait.id());
        return callbacks.size() == 1 && callbacks.get(0).equals(wait.pendingToolName());
    }

    /** Reconcile only requests created under the current consent, including after a restart. */
    @Scheduled(fixedDelayString = "${ai.chat.mcp-auto-approval-interval-ms:2000}")
    public void approvePendingMcpLookups() {
        if (mcpAutoApproval == null || continuations == null) return;
        // LIKE is only a bounded prefilter. The locked decision checks the exact stored consent.
        List<Row> eligible = jdbc.query("""
                SELECT q.* FROM ai_chat_question q JOIN ai_mcp_session_consent p
                    ON p.actor_id=q.requested_by AND p.session_id=q.session_id
                JOIN ai_chat_turn t ON t.active_run_id=q.run_id AND t.session_id=q.session_id
                    AND t.user_id=q.requested_by AND t.status='WAITING_QUESTION' AND t.question_id=q.id
                WHERE q.request_type='MCP_APPROVAL' AND q.state='PENDING' AND q.expires_at>? AND q.id>?
                    AND p.consent_id IS NOT NULL AND q.schema_json LIKE CONCAT('%',p.version,':',p.consent_id,'%') AND
                """ + MCP_WAITING + " ORDER BY q.id LIMIT " + MCP_BATCH, (rs, n) -> row(rs), StorageTime.now(), mcpCursor);
        // A superseded or newly ineligible wait must not starve newer decisions.
        mcpCursor = eligible.size() < MCP_BATCH ? "" : eligible.get(eligible.size() - 1).id();
        for (Row row : eligible) {
            try {
                answer(row.id(), new AnswerRequest("ANSWER", List.of(APPROVE_LOOKUP), null, row.version()),
                        row.requestedBy(), null, true);
            } catch (BusinessException noLongerEligible) {
                log.debug("MCP automatic decision unavailable for request {}: {}", row.id(), noLongerEligible.getCode());
            } catch (RuntimeException unavailable) {
                log.warn("MCP automatic decision failed for request {}: {}", row.id(), unavailable.getClass().getSimpleName());
            }
        }
    }

    public List<QuestionView> list(String sessionId, Long userId, boolean includeDescendants) {
        access.requireReadable(sessionId, userId);
        LinkedHashSet<String> scope = resolveScope(sessionId, includeDescendants);
        String placeholders = String.join(",", Collections.nCopies(scope.size(), "?"));
        Object[] ids = scope.toArray();
        List<Object> args = new ArrayList<>(scope);
        jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6) WHERE state='PENDING' "
                + "AND expires_at<=NOW(6) AND session_id IN (" + placeholders + ")", ids);
        args.add(userId);
        return jdbc.query("SELECT q.* FROM ai_chat_question q WHERE state='PENDING' AND session_id IN (" + placeholders + ") "
                        + "AND (request_type<>'MCP_APPROVAL' OR (requested_by=? AND " + MCP_WAITING + ")) ORDER BY created_at ASC",
                (rs, n) -> view(row(rs)), args.toArray());
    }

    public List<QuestionView> history(String sessionId, Long userId, boolean includeDescendants) {
        access.requireReadable(sessionId, userId);
        LinkedHashSet<String> scope = resolveScope(sessionId, includeDescendants);
        String placeholders = String.join(",", Collections.nCopies(scope.size(), "?"));
        Object[] ids = scope.toArray();
        jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6) WHERE state='PENDING' "
                + "AND expires_at<=NOW(6) AND session_id IN (" + placeholders + ")", ids);
        List<Object> args = new ArrayList<>(scope);
        args.add(userId);
        return jdbc.query("SELECT * FROM ai_chat_question WHERE state<>'PENDING' AND session_id IN ("
                        + placeholders + ") AND (request_type<>'MCP_APPROVAL' OR requested_by=?) "
                        + "ORDER BY created_at ASC LIMIT 200", (rs, n) -> view(row(rs)), args.toArray());
    }

    @Scheduled(fixedDelay = 15000)
    public void expirePending() {
        List<Row> expired = jdbc.query("SELECT * FROM ai_chat_question WHERE state='PENDING' "
                + "AND expires_at<=NOW(6) ORDER BY expires_at LIMIT 100", (rs, n) -> row(rs));
        for (Row row : expired) {
            if (resolve(row.id(), "EXPIRED", null, null)) {
                if (continuations != null) continuations.markExpiredByWaitRef(row.id());
                if (chatTurns != null) {
                    chatTurns.markQuestionExpired(row.sessionId(), row.runId(), row.id());
                }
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
                rs.getLong("request_version"), rs.getObject("created_at", LocalDateTime.class),
                rs.getObject("expires_at", LocalDateTime.class), rs.getString("answer_json"),
                rs.getObject("resolved_by", Long.class), rs.getString("request_type"),
                rs.getObject("requested_by", Long.class));
    }

    private QuestionView view(Row row) {
        JsonNode schema = schema(row);
        List<String> options = new ArrayList<>();
        schema.path("options").forEach(node -> { if (node.isTextual()) options.add(node.asText()); });
        List<String> answerValues = new ArrayList<>();
        String answerText = null;
        boolean automaticallyApproved = false;
        if (row.answerJson() != null) {
            try {
                JsonNode answer = json.readTree(row.answerJson());
                answer.path("values").forEach(node -> { if (node.isTextual()) answerValues.add(node.asText()); });
                answerText = answer.path("text").isTextual() ? answer.path("text").asText() : null;
                automaticallyApproved = MCP_APPROVAL.equals(row.requestType()) && "ANSWERED".equals(row.state())
                        && answer.path("mcpAutoConsent").isTextual();
            } catch (Exception ignored) { /* corrupt answer is shown as missing */ }
        }
        return new QuestionView(row.id(), row.sessionId(), row.runId(), row.question(), options,
                schema.path("multiple").asBoolean(false), schema.path("allowText").asBoolean(true),
                schema.path("allowSkip").asBoolean(false), row.state(), row.version(),
                ChatTimestamps.toOffsetIso(row.createdAt()), ChatTimestamps.toOffsetIso(row.expiresAt()),
                answerValues, answerText, row.resolvedBy(),
                row.requestType(), automaticallyApproved);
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

    private void notifyAfterCommit(String id) {
        if (notifications == null) return;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { notifications.resolveRequest(id); }
            });
        } else {
            notifications.resolveRequest(id);
        }
    }
}
