package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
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
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.BooleanSupplier;

import static com.easyshell.server.ai.service.ChatAskSuspensions.ASK_COMMITTED;
import static com.easyshell.server.ai.service.ChatAskSuspensions.ASK_LINKED;
import static com.easyshell.server.ai.service.ChatAskSuspensions.ASK_WAITING;
import static com.easyshell.server.ai.service.ChatAskSuspensions.QUESTION_BINDING;
import static com.easyshell.server.ai.service.OpsConfigurationQuestions.CLOSED;

/** Persistent, recoverable structured questions; answers are atomic and only active users can decide. */
@Service
public class AiChatQuestionService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiChatQuestionService.class);
    public static final String MCP_APPROVAL = "MCP_APPROVAL";
    public static final String SKILL_APPROVAL = "SKILL_APPROVAL";
    private static final String APPROVE_LOOKUP = "Approve this one lookup";
    private static final int MCP_BATCH = 25;
    private String mcpCursor = "";
    /** A safety valve for a blocked tool thread, not a UX deadline. */
    static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    static final int MAX_SCOPE_SESSIONS = AiChatReadScope.MAX_SESSIONS;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate reads;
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
        this.reads = new NamedParameterJdbcTemplate(jdbc);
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
                               boolean automaticallyApproved, SkillExecution skillExecution, boolean canReplaceWithMessage) {}
    public record SkillExecution(String skillId, String name, long revision, String path, String language,
                                 String digest, String inputJson) {}
    public record SkillClaim(SkillExecution execution, List<String> resources, BooleanSupplier withdrawn) {}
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

    private static boolean skillRun(AiToolContext context, String runId) {
        var run = OrchestrationRun.current();
        return context.executionMode() == ChatExecutionMode.BUILD && context.scope() instanceof AiToolContext.Global
                && ChatSessionLinks.NONE.equals(context.links()) && runId != null && !runId.isBlank()
                && (run == null || !run.isCancelled() && !run.isFailed() && !run.isDelegated()
                    && runId.equals(run.runId()) && run.matchesInteractiveToolContext(context));
    }

    public String requestSkillApproval(AiToolContext context, String runId, String callId, String invocationId,
                                       String argumentsDigest, String catalogRevision, SkillExecution review,
                                       List<String> resources) {
        if (continuations == null || !skillRun(context, runId) || callId == null || callId.isBlank()
                || callId.length() > 128 || invocationId == null || !invocationId.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new BusinessException(409, "SKILL_APPROVAL_UNAVAILABLE");
        }
        access.requireReadable(context.sessionId(), context.userId());
        String id = UUID.randomUUID().toString();
        var run = OrchestrationRun.current();
        if (run != null) run.quiescence().whenComplete((ignored, failure) -> cancelUnpublishedAsk(id));
        transaction.executeWithoutResult(tx -> {
            if (!SkillApproval.lockAttempt(jdbc, context, runId, null) || !skillRun(context, runId)) {
                throw new BusinessException(409, "QUESTION_RUN_ENDED");
            }
            var now = StorageTime.now().truncatedTo(ChronoUnit.MICROS);
            var expiry = now.plus(continuations.defaultQuestionTtl());
            var approval = new SkillApproval(id, context.sessionId(), context.userId(), runId, callId,
                    invocationId, argumentsDigest, catalogRevision, expiry.toString(), review, resources);
            jdbc.update("""
                    INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,
                        state,request_version,created_at,expires_at,requested_by) VALUES(?,?,?,?,?,?,'PENDING',1,?,?,?)
                    """, id, context.sessionId(), runId, SKILL_APPROVAL, review.path(), approval.schema().toString(),
                    now, expiry, context.userId());
            audit.logSync(context.userId(), users.requireActive(context.userId()).getUsername(),
                    "AI_CHAT_QUESTION_SKILL_APPROVAL", "ai_chat_question", id, "session=" + context.sessionId(),
                    context.sourceIp(), "success");
        });
        return id;
    }

    /** Commit consumption before resolving the source and dispatching. A lost acknowledgement cannot resend. */
    public SkillClaim claimSkillApproval(AiToolContext context, String continuationId, String callId,
                                         String invocationId, String successor, String catalogRevision) {
        if (continuations == null || continuationId == null || callId == null || invocationId == null
                || !skillRun(context, successor)) return null;
        return transaction.execute(tx -> {
            var wait = continuations.find(continuationId);
            if (wait == null || !continuationId.equals(wait.id()) || !context.userId().equals(wait.userId())
                    || !context.sessionId().equals(wait.sessionId()) || !"RESUMED".equals(wait.state())
                    || !successor.equals(wait.successorRunId()) || successor.equals(wait.suspendedRunId())
                    || !callId.equals(wait.pendingToolCallId()) || !SkillScriptTools.NAME.equals(wait.pendingToolName())
                    || wait.payloadVersion() != ContinuationPayload.CURRENT_VERSION || wait.payloadJson() != null
                    || wait.parentLinkRequired() || wait.parentContinuationId() != null
                    || !SkillApproval.lockAttempt(jdbc, context, successor, wait.suspendedRunId())
                    || !ChatAskSuspensions.lockDecision(jdbc, json, wait, null)
                    || !wait.equals(continuations.lockedByWaitRef(wait.waitRef()))) return null;
            var row = locked(wait.waitRef());
            var approval = SkillApproval.unclaimed(row.schemaJson(), row.question(), row.id(), context.sessionId(),
                    context.userId(), wait.suspendedRunId(), callId, invocationId, row.expiresAt());
            if (approval == null || !catalogRevision.equals(approval.catalogRevision())) return null;
            if ("REJECTED".equals(row.state())) return new SkillClaim(null, List.of(), () -> true);
            var user = users.requireActive(context.userId());
            access.requireReadable(context.sessionId(), context.userId());
            var now = StorageTime.now();
            if (!skillRun(context, successor) || !row.expiresAt().isAfter(now)
                    || jdbc.update("""
                        UPDATE ai_chat_question SET schema_json=? WHERE id=? AND state='ANSWERED'
                          AND request_version=1 AND expires_at>? AND schema_json=?
                        """, approval.schema().put("claimedBy", successor).toString(), row.id(), now, row.schemaJson()) != 1) {
                return null;
            }
            audit.logSync(context.userId(), user.getUsername(), "AI_SKILL_SCRIPT_CLAIMED", "ai_chat_question",
                    row.id(), "revision=" + approval.review().revision() + " digest=" + approval.review().digest(),
                    context.sourceIp(), "success");
            return new SkillClaim(approval.review(), approval.resources(),
                    approval.withdrawalGuard(jdbc, successor, row.expiresAt()));
        });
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

    /** A failed commit acknowledgement is ambiguous. Only the exact committed tool call may
     * finish its origin as suspended; never reinsert the wait or revert a racing decision. */
    public String committedAsk(AiToolContext context, String runId, String loopKind, String kind,
                               String ref, String callId, String toolName) {
        return transaction.execute(tx -> jdbc.queryForList("""
                SELECT c.id FROM ai_chat_continuation c JOIN ai_chat_question q ON q.id=c.wait_ref
                WHERE c.session_id=? AND c.user_id=? AND c.suspended_run_id=? AND c.loop_kind=?
                  AND c.wait_kind=? AND c.wait_ref=? AND c.pending_tool_call_id=? AND c.pending_tool_name=? AND
                """ + ASK_COMMITTED, String.class, context.sessionId(), context.userId(), runId,
                loopKind, kind, ref, callId, toolName).stream().findFirst().orElse(null));
    }

    /** Serialize with decisions so a late publisher cannot recreate an unread question. */
    public void notifySuspendedAsk(String continuationId) {
        if (notifications == null || continuationId == null) return;
        transaction.executeWithoutResult(tx -> {
            var questions = jdbc.query("""
                    SELECT q.* FROM ai_chat_question q
                    WHERE q.state='PENDING' AND q.id=(SELECT wait_ref FROM ai_chat_continuation WHERE id=?)
                      AND q.requested_by IS NOT NULL AND EXISTS (
                        SELECT 1 FROM ai_chat_continuation c WHERE c.id=? AND
                    """ + ASK_WAITING + ") AND NOT " + CLOSED + " FOR UPDATE",
                    (rs, n) -> row(rs), continuationId, continuationId);
            for (Row q : questions) {
                if (q.expiresAt().isAfter(StorageTime.now())) {
                    notifications.questionPending(q.requestedBy(), q.sessionId(), q.runId(), q.id(), q.question());
                }
            }
        });
    }

    /** Stage a durable ASK privately. Only callers without an admitted run use the legacy direct path. */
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
        OrchestrationRun run = OrchestrationRun.current();
        if (run != null && (run.isCancelled() || run.runId() == null || run.runId().isBlank()
                || run.sessionId() != null && !run.sessionId().equals(context.sessionId()))) {
            throw new BusinessException(409, "QUESTION_RUN_ENDED");
        }
        String runId = run != null ? run.runId() : activeRun(context.sessionId());
        ObjectNode schema = json.createObjectNode();
        ArrayNode optionArray = schema.putArray("options");
        normalized.forEach(optionArray::add);
        schema.put("multiple", Boolean.TRUE.equals(multiple));
        schema.put("allowText", normalized.isEmpty() || !Boolean.FALSE.equals(allowText));
        schema.put("allowSkip", Boolean.TRUE.equals(allowSkip));
        LocalDateTime expiresAt = StorageTime.now().plusSeconds(timeout);
        // created_at is a display/order column and must share the JVM-local convention used by
        // ai_chat_message. Expiry uses the same storage clock.
        LocalDateTime createdAt = StorageTime.now();
        if (run != null) {
            // Arm cleanup before the insert: commit may succeed without an acknowledgement.
            run.quiescence().whenComplete((ignored, failure) -> {
                if (!run.isWaitingInput()) cancelUnpublishedAsk(id);
            });
        }
        transaction.executeWithoutResult(status -> {
            // A direct question has no later suspension commit at which to check the plan.
            if (runId == null && !OpsConfigurationQuestions.lockCurrent(jdbc, context.sessionId(), null, context.userId())) {
                throw new BusinessException(409, "QUESTION_RUN_ENDED");
            }
            jdbc.update("INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,"
                            + "state,request_version,created_at,expires_at,requested_by) VALUES(?,?,?,?,?,?,'PENDING',1,?,?,?)",
                    id, context.sessionId(), runId, "ASK", text, schema.toString(), createdAt, expiresAt, context.userId());
            audit.logSync(context.userId(), users.requireActive(context.userId()).getUsername(),
                    "AI_CHAT_QUESTION_ASK", "ai_chat_question", id, "session=" + context.sessionId(),
                    context.sourceIp(), "success");
        });
        if (runId == null && notifications != null) {
            notifications.questionPending(context.userId(), context.sessionId(), null, id, text);
        }
        ObjectNode waiting = json.createObjectNode();
        waiting.put("status", "WAITING_INPUT");
        waiting.put("questionId", id);
        return waiting.toString();
    }

    private void cancelUnpublishedAsk(String id) {
        try {
            transaction.executeWithoutResult(tx -> jdbc.update("""
                    UPDATE ai_chat_question SET state='CANCELLED',resolved_at=?
                    WHERE id=? AND request_type IN ('ASK','SKILL_APPROVAL') AND state='PENDING'
                      AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation WHERE wait_ref=?)
                    """, StorageTime.now(), id, id));
        } catch (RuntimeException failure) {
            log.warn("Unpublished question cleanup deferred for {}", id);
        }
    }

    /** Only the trusted askUser tool can suspend, and only for a PENDING row of this session/run. */
    public String waitingQuestionId(AiToolContext context, String toolName, String result) {
        if (context == null || !"askUser".equals(toolName) || result == null || result.isBlank()) return null;
        JsonNode receipt;
        try {
            receipt = json.readTree(result);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return null;
        }
        if (!"WAITING_INPUT".equals(receipt.path("status").textValue())) return null;
        Pending pending = pendingQuestion(context, receipt.path("questionId").textValue(), false);
        return pending == null ? null : pending.questionId();
    }

    private record DecisionTarget(String sessionId, String runId, String requestType) {}

    private DecisionTarget pendingRow(String id) {
        var rows = jdbc.query("SELECT session_id,run_id,request_type FROM ai_chat_question WHERE id=?",
                (rs, n) -> new DecisionTarget(rs.getString(1), rs.getString(2), rs.getString(3)), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Trusted-origin gate for a suspension: the referenced question must still belong to this run and session. */
    public Pending pendingQuestion(AiToolContext context, String questionId) {
        return pendingQuestion(context, questionId, true);
    }

    private Pending pendingQuestion(AiToolContext context, String questionId, boolean allowApprovals) {
        if (continuations == null || questionId == null || questionId.isBlank()) return null;
        List<Pending> rows = jdbc.query("SELECT id,session_id,run_id,expires_at FROM ai_chat_question "
                        + "WHERE id=? AND state='PENDING' AND session_id=? "
                        + "AND ((request_type='ASK' AND (requested_by IS NULL OR requested_by=?)) "
                        + "OR (request_type IN ('MCP_APPROVAL','SKILL_APPROVAL') AND ? AND requested_by=?))",
                (rs, n) -> new Pending(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, LocalDateTime.class)), questionId, context.sessionId(), context.userId(),
                allowApprovals, context.userId());
        if (rows.isEmpty()) return null;
        Pending pending = rows.get(0);
        if (!pending.expiresAt().isAfter(StorageTime.now())) return null;
        if (pending.runId() == null || !pending.runId().equals(activeRun(context.sessionId()))) return null;
        return pending;
    }

    /** A restart loses in-process waiters; durable continuations own their own recovery. */
    @EventListener(ApplicationReadyEvent.class)
    public void cancelOrphanedPending() {
        // A conflicting active reference is not an orphan. Only the suspension owner can
        // cancel its question; the stricter ASK binding still gates visibility and decisions.
        String orphan = continuations == null ? "q.state='PENDING'" : """
                q.state='PENDING' AND NOT EXISTS (
                    SELECT 1 FROM ai_chat_run_snapshot r WHERE r.run_id=q.run_id
                      AND r.session_id=q.session_id AND r.finished=FALSE)
                AND NOT EXISTS (
                    SELECT 1 FROM ai_chat_continuation c WHERE c.wait_ref=q.id
                      AND c.state IN ('WAITING','READY','RESUMING'))
                """;
        var ids = jdbc.queryForList("SELECT q.id FROM ai_chat_question q WHERE " + orphan, String.class);
        for (int i = 0; i < ids.size(); i += 500) {
            var page = ids.subList(i, Math.min(ids.size(), i + 500));
            int changed = reads.update("""
                    UPDATE ai_chat_question q SET state='CANCELLED',resolved_at=:now
                    WHERE q.id IN (:ids) AND
                    """ + orphan, Map.of("ids", page, "now", StorageTime.now()));
            // If publication won a race, terminal notice reconciliation will resolve just the losers.
            if (notifications != null && changed == page.size()) page.forEach(notifications::resolveRequest);
        }
        if (notifications == null || continuations == null) return;
        // A crash between suspension commit and the notification callback leaves no notice to resolve.
        var missed = jdbc.queryForList("""
                SELECT c.id FROM ai_chat_question q JOIN ai_chat_continuation c ON c.wait_ref=q.id
                WHERE q.requested_by IS NOT NULL AND q.expires_at>? AND
                """ + ASK_WAITING + " AND NOT " + CLOSED + """
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_notification n
                      WHERE n.user_id=q.requested_by AND n.dedupe_key=CONCAT('question:',q.id))
                """, String.class, expiryCutoff());
        for (String id : missed) {
            try { notifySuspendedAsk(id); }
            catch (RuntimeException failure) { log.warn("Question notification unavailable for continuation {}", id); }
        }
    }

    public AnswerResult answer(String questionId, AnswerRequest request, Long userId, String sourceIp) {
        return answer(questionId, request, userId, sourceIp, false);
    }

    private AnswerResult answer(String questionId, AnswerRequest request, Long userId, String sourceIp, boolean automatic) {
        users.requireActive(userId);
        if (request == null || request.expectedVersion() < 1) throw new BusinessException(400, "QUESTION_VERSION_REQUIRED");
        record Decided(QuestionView view, String continuationId) { }
        Decided decided = transaction.execute(status -> {
            var pending = pendingRow(questionId);
            if (pending == null) throw new BusinessException(404, "QUESTION_NOT_FOUND");
            String scanTurn = access.lockDecisionTurn(pending.sessionId(), pending.runId(), userId);
            boolean current = !"ASK".equals(pending.requestType())
                    || OpsConfigurationQuestions.lockCurrent(jdbc, pending.sessionId(), pending.runId(), userId);
            // Match recovery's snapshot -> question -> continuation order. Check eligibility after actor validation.
            String suspendedRunId = Objects.toString(pending.runId(), "");
            boolean resumable = continuations != null
                    && continuations.lockResumableOrigin(pending.sessionId(), suspendedRunId);
            Row row = locked(questionId);
            if (!pending.sessionId().equals(row.sessionId()) || !Objects.equals(pending.runId(), row.runId())
                    || !Objects.equals(pending.requestType(), row.requestType())) {
                throw new BusinessException(409, "QUESTION_RUN_ENDED");
            }
            access.requireReadable(row.sessionId(), userId);
            boolean mcp = MCP_APPROVAL.equals(row.requestType());
            boolean skill = SKILL_APPROVAL.equals(row.requestType());
            if ((mcp || skill) && !Objects.equals(row.requestedBy(), userId)) {
                throw new BusinessException(404, "QUESTION_NOT_FOUND");
            }
            if (row.requestedBy() != null && !row.requestedBy().equals(userId)) {
                throw new BusinessException(403, "QUESTION_ACTOR_MISMATCH");
            }
            if (!current) throw new BusinessException(409, "QUESTION_RUN_ENDED");
            String consent = automatic ? schema(row).path("mcpAutoConsent").textValue() : null;
            if (!"PENDING".equals(row.state())) throw new BusinessException(409, "QUESTION_ALREADY_DECIDED");
            if (!row.expiresAt().isAfter(StorageTime.now())) {
                throw new BusinessException(409, "QUESTION_EXPIRED");
            }
            if (row.version() != request.expectedVersion()) throw new BusinessException(409, "QUESTION_VERSION_CONFLICT");
            boolean durableAsk = "ASK".equals(row.requestType()) && row.runId() != null;
            AiChatContinuationService.Row continuation = continuations == null ? null
                    : continuations.lockedByWaitRef(questionId);
            if (continuation != null) {
                if (!Objects.equals(continuation.userId(), userId)) {
                    throw new BusinessException(403, "QUESTION_ACTOR_MISMATCH");
                }
                if (!resumable || !"WAITING".equals(continuation.state()) || continuation.successorRunId() != null
                        || !continuation.expiresAt().isAfter(StorageTime.now())
                        || !row.id().equals(continuation.waitRef()) || !row.sessionId().equals(continuation.sessionId())
                        || !suspendedRunId.equals(continuation.suspendedRunId())
                        || !"QUESTION".equals(continuation.waitKind()) || continuations.retired(continuation)
                        || mcp && !"MAIN".equals(continuation.loopKind())) {
                    throw new BusinessException(409, "QUESTION_RUN_ENDED");
                }
                // Use a current locking read, not the pre-lock snapshot taken by pendingRow.
                if ((durableAsk || skill) && jdbc.queryForList("""
                        SELECT c.id FROM ai_chat_question q JOIN ai_chat_continuation c ON c.wait_ref=q.id
                        WHERE q.id=? AND c.id=? AND
                        """ + ASK_WAITING + " FOR UPDATE", String.class, questionId, continuation.id()).isEmpty()) {
                    throw new BusinessException(409, "QUESTION_RUN_ENDED");
                }
                if (skill && (automatic || scanTurn != null || !questionId.equals(row.id())
                        || !SkillScriptTools.NAME.equals(continuation.pendingToolName())
                        || !SkillApproval.matches(row.schemaJson(), row.question(), row.id(), row.sessionId(), userId,
                            row.runId(), continuation.loopKind(), continuation.pendingToolCallId(), row.expiresAt(),
                            continuations.payload(continuation)))) throw new BusinessException(409, "QUESTION_RUN_ENDED");
                continuations.requireDecisionAttempt(scanTurn, continuation, userId);
            } else if (durableAsk || scanTurn != null || mcp || skill
                    || runs != null && row.runId() != null && !runs.isActive(row.runId())) {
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
            if (skill && ((request.text() != null && !request.text().isEmpty())
                    || !("ANSWER".equals(request.action()) && List.of(SkillApproval.OPTION).equals(request.values())
                    || "REJECT".equals(request.action()) && (request.values() == null || request.values().isEmpty())))) {
                throw new BusinessException(400, "SKILL_APPROVAL_DECISION_INVALID");
            }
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
            String answerJson = !state.equals("ANSWERED") ? null
                    : skill ? SkillApproval.answer(row.schemaJson(), continuation.id()) : answer.toString();
            int updated = jdbc.update("UPDATE ai_chat_question SET state=?,answer_json=?,resolved_at=NOW(6),"
                            + "resolved_by=? WHERE id=? AND state='PENDING' AND request_version=?",
                    state, answerJson, userId, questionId, row.version());
            if (updated != 1) throw new BusinessException(409, "QUESTION_ALREADY_DECIDED");
            if (continuation != null) {
                String forModel = result(state, questionId, mcp || skill ? null : answerJson);
                if (continuations.markReady(questionId, forModel) == null)
                    throw new BusinessException(409, "QUESTION_ALREADY_DECIDED");
            }
            var kind = skill ? ChatInputs.Kind.SKILL_APPROVAL : automatic ? ChatInputs.Kind.MCP_AUTO
                    : mcp ? ChatInputs.Kind.MCP_APPROVAL : ChatInputs.Kind.ASK;
            ChatInputs.decision(jdbc, row.sessionId(), userId, row.runId(), continuation == null ? null : continuation.id(),
                    new ChatInputs.Origin(kind, automatic ? null : userId, questionId), state);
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

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<QuestionView> list(String sessionId, Long userId, boolean includeDescendants) {
        return pending(readParameters(resolveScope(sessionId, userId, includeDescendants)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<QuestionView> history(String sessionId, Long userId, boolean includeDescendants) {
        return history(sessionId, userId, includeDescendants, null, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<QuestionView> history(String sessionId, Long userId, boolean includeDescendants,
                                      String beforeCreatedAt, String beforeId) {
        var params = readParameters(resolveScope(sessionId, userId, includeDescendants));
        if (beforeCreatedAt != null || beforeId != null) {
            if (beforeCreatedAt == null || beforeCreatedAt.isBlank() || beforeId == null
                    || beforeId.isBlank() || beforeId.length() > 64) {
                throw new BusinessException(400, "QUESTION_HISTORY_CURSOR_INVALID");
            }
            params.addValue("beforeCreatedAt", StorageTime.parse(beforeCreatedAt)).addValue("beforeId", beforeId);
        }
        return history(params);
    }

    record QuestionLists(List<QuestionView> pending, List<QuestionView> history) {}

    /** Both lists use the same read snapshot and deadline, even if the expiry worker runs between them. */
    QuestionLists snapshot(AiChatReadScope scope) {
        access.requireReadable(scope.root(), scope.userId());
        var params = readParameters(scope);
        return new QuestionLists(pending(params), history(params));
    }

    private static LocalDateTime expiryCutoff() {
        // Do not let a driver round the cutoff into the next TIMESTAMP(6) tick.
        return StorageTime.now().truncatedTo(ChronoUnit.MICROS);
    }

    private MapSqlParameterSource readParameters(AiChatReadScope scope) {
        return new MapSqlParameterSource("sessions", scope.ids())
                .addValue("actor", scope.userId()).addValue("cutoff", expiryCutoff());
    }

    private List<QuestionView> pending(MapSqlParameterSource params) {
        return reads.query("""
                SELECT q.*, CASE WHEN q.requested_by=:actor AND
                """ + ChatAskSuspensions.REPLACEABLE_ASK_SCOPE + """
                THEN TRUE ELSE FALSE END AS can_replace FROM ai_chat_question q
                WHERE q.session_id IN (:sessions) AND q.state='PENDING' AND q.expires_at>:cutoff
                  AND (q.request_type NOT IN ('ASK','SKILL_APPROVAL') OR (q.request_type='ASK' AND q.run_id IS NULL) OR EXISTS (
                    SELECT 1 FROM ai_chat_continuation c WHERE c.user_id=:actor AND
                """ + ASK_WAITING + """
                  ))
                  AND (q.request_type<>'MCP_APPROVAL' OR (q.requested_by=:actor AND
                """ + MCP_WAITING + ")) AND NOT " + CLOSED + " ORDER BY q.created_at, q.id",
                params, (rs, n) -> view(row(rs), rs.getString("state"), rs.getBoolean("can_replace")));
    }

    private List<QuestionView> history(MapSqlParameterSource params) {
        String earlier = params.hasValue("beforeId") ? """
                AND (q.created_at<:beforeCreatedAt OR (q.created_at=:beforeCreatedAt AND q.id<:beforeId))
                """ : "";
        var page = reads.query("""
                SELECT q.* FROM ai_chat_question q
                WHERE q.session_id IN (:sessions) AND (q.state<>'PENDING' OR q.expires_at<=:cutoff OR
                """ + CLOSED + """
                  )
                  AND (q.request_type NOT IN ('MCP_APPROVAL','SKILL_APPROVAL') OR q.requested_by=:actor)
                  AND (q.request_type NOT IN ('ASK','SKILL_APPROVAL') OR (q.request_type='ASK' AND q.run_id IS NULL) OR EXISTS (
                    SELECT 1 FROM ai_chat_continuation c WHERE
                """ + QUESTION_BINDING + " AND " + ASK_LINKED + ")) " + earlier
                + "ORDER BY q.created_at DESC, q.id DESC LIMIT 200", params, (rs, n) -> {
            var row = row(rs);
            if (!"PENDING".equals(row.state())) return view(row);
            // Reads stay side-effect free even before the terminal worker catches up.
            return view(row, row.expiresAt().isAfter((LocalDateTime) params.getValue("cutoff")) ? "CANCELLED" : "EXPIRED");
        });
        Collections.reverse(page);
        return page;
    }

    private AiChatReadScope resolveScope(String sessionId, Long userId, boolean includeDescendants) {
        access.requireReadable(sessionId, userId);
        if (!includeDescendants) return new AiChatReadScope(sessionId, userId, Set.of(sessionId));
        return AiChatReadScope.tree(sessionId, userId, (actor, parents, seen, limit) -> reads.queryForList("""
                SELECT id FROM ai_chat_session WHERE user_id=:actor AND archived_at IS NULL
                  AND parent_session_id IN (:parents) AND id NOT IN (:seen) ORDER BY id LIMIT :limit
                """, Map.of("actor", actor, "parents", parents, "seen", seen, "limit", limit.getPageSize()),
                String.class), "QUESTION_SCOPE_TOO_LARGE");
    }

    // Exclude incompatible records before paging and recheck on the winning update.
    private static final String DUE_QUESTION = """
            q.state='PENDING' AND q.expires_at<=? AND NOT EXISTS (
                SELECT 1 FROM ai_chat_continuation c WHERE c.wait_ref=q.id
                  AND (c.payload_version NOT IN (1,%d) OR c.successor_run_id IS NOT NULL
                    OR c.session_id<>q.session_id OR c.suspended_run_id<>COALESCE(q.run_id,'')
                    OR (q.requested_by IS NOT NULL AND c.user_id<>q.requested_by)
                    OR c.expires_at<>q.expires_at OR c.wait_kind<>'QUESTION'
                    OR c.parent_continuation_id IS NOT NULL OR c.parent_link_required=TRUE))
            """.formatted(com.easyshell.server.ai.orchestrator.ContinuationPayload.CURRENT_VERSION);

    @Scheduled(fixedDelay = 15000)
    public void expirePending() {
        LocalDateTime cutoff = expiryCutoff();
        List<Row> expired = jdbc.query("SELECT q.* FROM ai_chat_question q WHERE " + DUE_QUESTION
                + " ORDER BY q.expires_at,q.id LIMIT 100", (rs, n) -> row(rs), cutoff);
        for (Row row : expired) {
            if (expire(row, cutoff)) {
                if (continuations != null) continuations.markExpiredByWaitRef(row.id());
                if (chatTurns != null) {
                    chatTurns.markQuestionExpired(row.sessionId(), row.runId(), row.id());
                }
                if (notifications != null) notifications.resolveRequest(row.id());
            }
        }
    }

    private boolean expire(Row row, LocalDateTime cutoff) {
        Boolean changed = transaction.execute(status -> jdbc.update(
                "UPDATE ai_chat_question q SET state='EXPIRED',answer_json=NULL,resolved_at=NOW(6),resolved_by=NULL "
                        + "WHERE q.id=? AND q.request_version=? AND " + DUE_QUESTION,
                row.id(), row.version(), cutoff) == 1);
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
        return view(row, row.state());
    }

    private QuestionView view(Row row, String state) {
        return view(row, state, false);
    }

    private QuestionView view(Row row, String state, boolean canReplaceWithMessage) {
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
        // The reviewed input can contain package assets. Keep it out of decision receipts and history.
        var skill = "PENDING".equals(state) && SKILL_APPROVAL.equals(row.requestType())
                ? SkillApproval.read(row.schemaJson()) : null;
        return new QuestionView(row.id(), row.sessionId(), row.runId(), row.question(), options,
                schema.path("multiple").asBoolean(false), acceptsText(row, schema, options),
                schema.path("allowSkip").asBoolean(false), state, row.version(),
                ChatTimestamps.toOffsetIso(row.createdAt()), ChatTimestamps.toOffsetIso(row.expiresAt()),
                answerValues, answerText, row.resolvedBy(),
                row.requestType(), automaticallyApproved, skill == null ? null : skill.review(), canReplaceWithMessage);
    }

    private JsonNode schema(Row row) {
        try { return json.readTree(row.schemaJson()); }
        catch (Exception invalid) { return json.createObjectNode(); }
    }

    private static boolean acceptsText(Row row, JsonNode schema, List<String> options) {
        // Older open questions could have no possible answer. Never relax an approval schema.
        return "ASK".equals(row.requestType()) && (options.isEmpty() || schema.path("allowText").asBoolean(true));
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
        if (!acceptsText(row, schema, options) && !freeText.isEmpty())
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
