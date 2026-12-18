package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.vo.ChatTargetRef;
import com.easyshell.server.ai.orchestrator.ChatResourceSelection;
import com.easyshell.server.ai.orchestrator.ContinuationResume;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Direct submission provenance, not permission to perform a particular action or send a query. */
@Service
@RequiredArgsConstructor
public class HumanTurnProof {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SensitiveDataFilter filter;

    public record Proof(long actor, String sessionId, String turnId, String runId,
                        String submissionDigest, long messageId, String question,
                        String connectorId, List<String> connectorQueryIds) {
        public Proof {
            if (connectorQueryIds != null) connectorQueryIds = List.copyOf(connectorQueryIds);
        }

        /** A reconstructed draft has no outbound grant. */
        public Proof(long actor, String sessionId, String turnId, String runId,
                     String submissionDigest, long messageId, String question) {
            this(actor, sessionId, turnId, runId, submissionDigest, messageId, question, null, null);
        }
    }

    private record Admission(long actor, String session, String turn, String run, long runOrder,
                             String key, String request, String resource, Long workspace) { }
    private record Binding(WeakReference<OrchestratorRequest> primary, OrchestrationRun run, AiToolContext context,
                           long messageId, Long revision, int historySize, WeakReference<Message> instruction) {
        boolean matchesHistory(OrchestratorRequest request) {
            var history = request.getHistory();
            return history != null && history.size() == historySize && history.get(historySize - 1) == instruction.get();
        }
    }

    // A durable row alone must never revive a run or authorize a copy of the primary request.
    // Keep the exact ordered selection here only, never on a copyable orchestration or continuation request.
    private record Live(Admission admission, CompletableFuture<Void> lifetime, String connector, List<String> queryIds,
                        String messageDigest, AtomicReference<Binding> binding) { }
    private final ConcurrentHashMap<String, Live> active = new ConcurrentHashMap<>();
    private record Successor(OrchestratorRequest primary, OrchestrationRun run, AiToolContext context,
                             ContinuationResume resume, CompletableFuture<Void> lifetime) {}
    private final ConcurrentHashMap<String, Successor> successors = new ConcurrentHashMap<>();

    private static final String IDENTITY = """
            SELECT t.user_id, t.session_id, t.id, a.run_id, r.run_order, k.key_digest, k.request_digest,
                   s.resource_agent_id, s.workspace_cluster_id
            """;
    private static final String ATTEMPT = """
            FROM ai_chat_run_attempt a
            JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=a.session_id AND t.active_run_id=a.run_id
            JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=t.session_id
            JOIN ai_chat_submission k ON k.run_id=a.run_id AND k.session_id=t.session_id AND k.user_id=t.user_id
            JOIN ai_chat_session s ON s.id=t.session_id AND s.user_id=t.user_id
            JOIN sys_user u ON u.id=t.user_id AND u.status=1
            """;
    private static final String CURRENT = """
            WHERE a.run_id=? AND a.attempt_no=1 AND a.status='RUNNING' AND a.finished_at IS NULL
              AND t.status='RUNNING' AND t.finished_at IS NULL AND r.status='RUNNING' AND r.finished=FALSE
              AND s.parent_session_id IS NULL AND s.archived_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM ai_ops_start o WHERE o.run_id=a.run_id)
              AND NOT EXISTS (SELECT 1 FROM host_security_scan h WHERE h.ai_run_id=a.run_id)
              AND k.state='ASSOCIATED' AND k.created_at<=r.created_at
              AND NOT EXISTS (SELECT 1 FROM ai_chat_submission x WHERE x.run_id=a.run_id
                               AND (x.user_id<>k.user_id OR x.key_digest<>k.key_digest))
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt x WHERE x.turn_id=t.id AND x.attempt_no<>1)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=s.id
                               AND (x.run_order>r.run_order OR (x.finished=FALSE AND x.run_id<>r.run_id)))
              AND NOT EXISTS (SELECT 1 FROM ai_chat_turn x WHERE x.session_id=s.id AND x.id<>t.id
                               AND (x.status='RUNNING' OR x.created_at>t.created_at
                                    OR (x.created_at=t.created_at AND x.id>t.id)))
            """ + ChatSessionLinks.UNMANAGED;
    private static final String MESSAGE = """
            JOIN ai_chat_message m ON m.session_id=s.id AND m.id=?
            LEFT JOIN ai_chat_context_state c ON c.session_id=s.id
            LEFT JOIN ai_chat_context_entry e ON e.session_id=s.id AND e.revision=c.revision
                AND e.source_session_id=s.id AND e.source_message_id=m.id
            """;
    // A fork has a new root ID and no parent, even when it inherited an investigation.
    private static final String ORIGINAL = """
              AND m.role='user' AND m.tool_name IS NULL AND m.tool_call_id IS NULL
              AND m.process_data='{"executionMode":"BUILD"}'
              AND NOT EXISTS (SELECT 1 FROM ai_chat_message x WHERE x.session_id=s.id AND x.role='user'
                               AND (x.id>m.id OR x.created_at>m.created_at))
              AND c.branch_source_session_id IS NULL AND c.branch_from_message_id IS NULL AND c.branch_boundary IS NULL
              AND ((c.session_id IS NULL AND NOT EXISTS (
                      SELECT 1 FROM ai_chat_context_revision v WHERE v.session_id=s.id))
                   OR (e.ordinal IS NOT NULL AND EXISTS (
                      SELECT 1 FROM ai_chat_context_revision v WHERE v.session_id=s.id
                          AND v.revision=0 AND v.operation='INITIAL')
                      AND NOT EXISTS (SELECT 1 FROM ai_chat_context_entry x
                          WHERE x.session_id=s.id AND x.revision=c.revision
                            AND (x.ordinal>e.ordinal OR x.source_session_id<>s.id))))
            """;
    private static final String PROVEN = """
            JOIN ai_chat_human_turn p ON p.run_id=a.run_id AND p.run_order=r.run_order AND p.turn_id=t.id
                AND p.session_id=s.id AND p.actor_id=t.user_id AND p.message_id=m.id
                AND p.submission_digest=k.key_digest AND p.request_digest=k.request_digest
                AND p.message_digest=? AND (p.context_revision=c.revision
                     OR (p.context_revision IS NULL AND c.revision IS NULL))
            """;

    /** Called synchronously after the submission callback and turn registration, before subscription. */
    void register(AiChatRequest submitted, long actor, String session, String run, CompletableFuture<Void> lifetime) {
        if (!submitted.isInteractiveChat() || submitted.isQueuedChat() || submitted.getIncidentRef() != null
                || Boolean.TRUE.equals(submitted.getPlanConfirmed())
                || submitted.getAttachmentIds() != null && !submitted.getAttachmentIds().isEmpty()
                || AiChatService.executionMode(submitted) != ChatExecutionMode.BUILD || Boolean.FALSE.equals(submitted.getEnableTools())
                || submitted.getMessage() == null || submitted.getMessage().isBlank()
                || ChatResourceSelection.parse(submitted.getMessage()).selected()) return;
        var rows = jdbc.query(IDENTITY + ATTEMPT + CURRENT, (rs, n) -> admission(rs), run);
        if (rows.size() != 1) return;
        Admission a = rows.get(0);
        if (a.actor() != actor || !session.equals(a.session()) || !run.equals(a.run()) || a.turn().isBlank()
                || !a.key().matches("[a-f0-9]{64}") || !matchesRequest(submitted, a.request())) return;
        var ids = submitted.getConnectorQueryIds();
        var live = new Live(a, lifetime, submitted.getConnectorId(), ids == null ? null : List.copyOf(ids),
                digest(submitted.getMessage()), new AtomicReference<>());
        if (active.putIfAbsent(run, live) != null) throw denied();
        lifetime.whenComplete((ignored, failure) -> active.remove(run, live));
    }

    /** Only the writer's actual returned local message may complete registration. */
    void bind(OrchestratorRequest primary, AiChatMessage saved, CompletableFuture<Void> lifetime) {
        var run = primary.getRun();
        if (run == null || run.runId() == null) return;
        var live = active.get(run.runId());
        if (live == null || live.lifetime() != lifetime || !eligible(primary, live) || saved == null
                || saved.getId() == null || saved.getId() <= 0 || saved.getContent() == null
                || !primary.getSessionId().equals(saved.getSessionId())
                || !"user".equals(saved.getRole()) || !live.messageDigest().equals(digest(saved.getContent()))) return;
        if (live.binding().get() != null) throw denied();
        var context = primary.getToolContext() == null
                ? new AiToolContext(primary.getUserId(), primary.getSourceIp(), primary.getSessionId(), new AiToolContext.Global())
                : primary.getToolContext();
        var current = current(live, saved.getId(), context, false);
        if (current == null || !current.matches(primary)) return;
        var history = primary.getHistory();
        var binding = new Binding(new WeakReference<>(primary), run, context, saved.getId(), current.revision(),
                history.size(), new WeakReference<>(history.get(history.size() - 1)));
        var a = live.admission();
        jdbc.update("""
                INSERT INTO ai_chat_human_turn(run_id,run_order,turn_id,session_id,actor_id,submission_digest,
                    request_digest,message_id,message_digest,context_revision,resource_agent_id,workspace_cluster_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """, a.run(), a.runOrder(), a.turn(), a.session(), a.actor(), a.key(), a.request(),
                saved.getId(), live.messageDigest(), current.revision(), a.resource(), a.workspace());
        if (!live.binding().compareAndSet(null, binding)) throw denied();
    }

    /** After primary engine setup; transport workers may recheck the same live request without a thread-local run. */
    public Proof require(OrchestratorRequest request) {
        return verify(request).proof();
    }

    /** A successor may prepare an editable draft, never inherit the direct submission's other grants. */
    void bindDraftSuccessor(OrchestratorRequest request, CompletableFuture<Void> lifetime) {
        var resume = request.getResume();
        var run = request.getRun();
        if (resume == null || !resume.primaryQuestion()
                || !ChatSessionLinks.NONE.equals(request.getToolContext().links()) || !running(run)) return;
        var successor = new Successor(request, run, request.getToolContext(), resume, lifetime);
        if (successors.putIfAbsent(run.runId(), successor) != null) throw denied();
        lifetime.whenComplete((ignored, failure) -> successors.remove(run.runId(), successor));
    }

    public record DraftProof(Proof root, String producer, List<String> inputs) {}

    /** Discovery can include the current in-flight steer. Only requireDraft accepts a write. */
    public Proof offerDraft(OrchestratorRequest request) {
        return draft(request, true).root();
    }

    public DraftProof requireDraft(OrchestratorRequest request) {
        return draft(request, false);
    }

    private DraftProof draft(OrchestratorRequest request, boolean provisional) {
        var run = request.getRun();
        if (run == null || run.runId() == null || request.readOnlyTurn() || request.isRelayChat()) throw denied();
        var steers = run.humanSteers();
        var resume = request.getResume();
        if (resume == null && steers.isEmpty()) {
            var proof = require(request);
            return new DraftProof(proof, run.runId(), List.of(proof.question()));
        }
        var context = request.getToolContext();
        if (!request.isSiteInteractive() || !request.isEnableTools() || request.getIncidentRef() != null
                || request.getSelectedMcpId() != null || request.getTargetAgentIds() != null
                || request.getKnowledgeContext() != null || request.getExecutionMode() != ChatExecutionMode.BUILD
                || context == null || context.executionMode() != ChatExecutionMode.BUILD || !running(run)
                || run.executionMode() != ChatExecutionMode.BUILD || !context.sessionId().equals(run.sessionId())
                || !context.sessionId().equals(request.getSessionId()) || !context.userId().equals(request.getUserId())
                || !Objects.equals(context.sourceIp(), request.getSourceIp()) || !ChatSessionLinks.NONE.equals(context.links())
                || OrchestrationRun.current() != null && OrchestrationRun.current() != run) throw denied();
        if (resume == null) {
            var live = active.get(run.runId());
            var bound = live == null ? null : live.binding().get();
            if (bound == null || bound.primary().get() != request || bound.run() != run || !eligible(request, live)
                    || !bound.matchesHistory(request) || !bound.context().equals(context)) throw denied();
        } else {
            var registered = successors.get(run.runId());
            if (registered == null || registered.primary() != request || registered.run() != run
                    || registered.resume() != resume || !registered.context().equals(context)
                    || registered.lifetime().isDone()) throw denied();
        }
        var verified = DraftAdmission.verify(jdbc, filter, request, steers, provisional);
        if (verified == null || !running(run)) throw denied();
        if (resume == null) {
            var live = active.get(run.runId());
            var root = verified.root();
            if (live == null || !live.admission().key().equals(root.submissionDigest())
                    || !live.admission().turn().equals(root.turnId()) || live.binding().get().messageId() != root.messageId()
                    || !live.messageDigest().equals(digest(verified.inputs().get(0)))) throw denied();
        }
        return verified;
    }

    private record Verified(Proof proof, AiToolContext context) { }

    private Verified verify(OrchestratorRequest request) {
        var run = request == null ? null : request.getRun();
        if (run == null || run.runId() == null) throw denied();
        var live = active.get(run.runId());
        var bound = live == null ? null : live.binding().get();
        if (bound == null || bound.primary().get() != request || bound.run() != run || !eligible(request, live)
                || OrchestrationRun.current() != null && OrchestrationRun.current() != run
                || !bound.matchesHistory(request) || !bound.context().equals(request.getToolContext())
                || !Objects.equals(bound.context().sourceIp(), request.getSourceIp())
                || !request.getSessionId().equals(run.sessionId()) || run.executionMode() != ChatExecutionMode.BUILD) {
            throw denied();
        }
        var current = current(live, bound.messageId(), bound.context(), true);
        if (current == null || !Objects.equals(current.revision(), bound.revision())
                || !current.matches(request) || !running(run) || live.lifetime().isDone()) {
            throw denied();
        }
        var a = live.admission();
        return new Verified(new Proof(a.actor(), a.session(), a.turn(), a.run(), a.key(), bound.messageId(),
                current.question(), live.connector(), live.queryIds()), bound.context());
    }

    /** The same capture as the saved user row. Callers must still requalify hosts and generations. */
    public List<ChatTargetRef> capturedHostRefs(OrchestratorRequest request) {
        var refs = AiChatService.capturedTargetRefs(verify(request).context());
        return refs == null ? List.of() : refs;
    }

    private static boolean eligible(OrchestratorRequest request, Live live) {
        var a = live.admission();
        return request.isSiteInteractive() && request.isEnableTools() && !request.isReviewOnly()
                && request.getIncidentRef() == null && request.getResume() == null
                && request.getKnowledgeContext() == null
                && request.getExecutionMode() == ChatExecutionMode.BUILD && request.getTargetAgentIds() == null
                && request.getSelectedSkill() == null && request.getSelectedMcpId() == null
                && request.getSelectedKnowledgeBaseId() == null && Objects.equals(request.getConnectorId(), live.connector())
                && a.session().equals(request.getSessionId()) && Objects.equals(request.getUserId(), a.actor())
                && running(request.getRun()) && !live.lifetime().isDone();
    }

    private static boolean running(OrchestrationRun run) {
        return !run.isDelegated() && !run.isCancelled() && !run.isFailed() && !run.isWaitingInput()
                && !run.isStoppedByUser() && !run.quiescence().isDone();
    }

    private record Current(String question, Long revision) {
        boolean matches(OrchestratorRequest request) {
            var history = request.getHistory();
            return question.equals(request.getUserMessage()) && history != null && !history.isEmpty()
                    && history.get(history.size() - 1) instanceof UserMessage user
                    && !user.getMetadata().containsKey("easyshellReference") && question.equals(user.getText());
        }
    }

    private Current current(Live live, long message, AiToolContext context, boolean proven) {
        var a = live.admission();
        if (context.userId() != a.actor() || !context.sessionId().equals(a.session())
                || context.executionMode() != ChatExecutionMode.BUILD) return null;
        String sql = IDENTITY + ", m.content, m.server_target_refs_json, c.revision\n"
                + ATTEMPT + MESSAGE + (proven ? PROVEN : "") + CURRENT + ORIGINAL;
        var args = proven ? new Object[]{message, live.messageDigest(), a.run()} : new Object[]{message, a.run()};
        return jdbc.query(sql, rs -> {
            if (!rs.next() || !admission(rs).equals(a)) return null;
            String raw = rs.getString("content");
            if (!live.messageDigest().equals(digest(raw)) || !Objects.equals(rs.getString("server_target_refs_json"),
                    ChatTargetRef.writeServerColumn(AiChatService.capturedTargetRefs(context)))) return null;
            var current = new Current(filter.filter(raw), rs.getObject("revision", Long.class));
            return rs.next() ? null : current;
        }, args);
    }

    private static Admission admission(ResultSet rs) throws SQLException {
        return new Admission(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                rs.getString(6), rs.getString(7), rs.getString(8), rs.getObject(9, Long.class));
    }

    // Match AiChatSubmissionService's frozen, sorted DTO; source flags are server-only and checked separately.
    private boolean matchesRequest(AiChatRequest request, String expected) {
        try {
            var canonical = json.convertValue(request, new TypeReference<TreeMap<String, Object>>() { });
            if (expected.equals(digest(json.writeValueAsBytes(canonical)))) return true;
            // NON_NULL drops a submitted null before hashing. Reading that snapshot restores the DTO's BUILD default.
            return request.getExecutionMode() == ChatExecutionMode.BUILD && canonical.remove("executionMode") != null
                    && expected.equals(digest(json.writeValueAsBytes(canonical)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw denied();
        }
    }

    static String digest(String value) {
        return digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static BusinessException denied() {
        return new BusinessException(403, "DIRECT_CHAT_TURN_REQUIRED");
    }
}
