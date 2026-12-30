package com.easyshell.server.ai.context;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatMessageVO;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.ChatRunSegments;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.AuditLogService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Supplier;

import static com.easyshell.server.ai.context.AiMessageContextRequests.*;
import static com.easyshell.server.ai.context.AiMessageContextRepository.*;

@Service
public class AiMessageContextService {
    private final AiChatSessionRepository sessions;
    private final AiChatMessageRepository messages;
    private final AiSessionAccess access;
    private final AiMessageContextRepository store;
    private final SessionMutationLease leases;
    private final AuditLogService audit;
    private final AttachmentService attachments;
    private final TransactionTemplate transaction;
    private AiChatRuns chatRuns;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setChatRuns(AiChatRuns chatRuns) { this.chatRuns = chatRuns; }

    public AiMessageContextService(AiChatSessionRepository sessions, AiChatMessageRepository messages,
            AiSessionAccess access, AiMessageContextRepository store, SessionMutationLease leases,
            AuditLogService audit, AttachmentService attachments, PlatformTransactionManager manager) {
        this.sessions = sessions; this.messages = messages; this.access = access; this.store = store;
        this.leases = leases; this.audit = audit; this.attachments = attachments;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record ContextView(String sessionId, long revision, String branchSourceSessionId,
            Long branchFromMessageId, String branchBoundary, boolean canRestore,
            List<ContextMessage> activeMessages, List<ContextMessage> revertedMessages,
            boolean externalOperationsReverted, boolean hasMore, Long nextBeforeId,
            Long assistantId, AssistantState assistantState, Long appendBaseRevision) { }
    public enum AssistantState { ACTIVE, REVERTED, ABSENT }
    public record Page(List<ContextMessage> items, long revision, boolean hasMore, Long nextBeforeId,
                       boolean managed, AssistantState assistantState, Long appendBaseRevision) { }
    /** Presentation belongs to this context; provenance and attachments belong to the source. */
    public static final class ContextMessage extends AiChatMessageVO {
        private final String sourceSessionId;
        private Long contextOrdinal;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        public Long getContextOrdinal() { return contextOrdinal; }
        public ContextMessage(String sourceSessionId) { this.sourceSessionId = sourceSessionId; }
        public String getSourceSessionId() { return sourceSessionId; }
    }
    public record ForkView(String sessionId, long revision, String branchSourceSessionId,
            Long branchFromMessageId, String branchBoundary, boolean externalOperationsReverted) { }

    /** Original source IDs are intentional: attachment lookups must use the original pair. */
    @Transactional(readOnly = true)
    public List<AiChatMessage> activeMessages(String sessionId, Long userId) {
        access.requireReadable(sessionId, userId);
        return store.state(sessionId).map(state -> resolve(store.entries(sessionId, state.revision()), userId))
                .orElseGet(() -> localHistory(sessionId));
    }

    @Transactional(readOnly = true)
    public ContextView read(String sessionId, Long userId) {
        return read(sessionId, userId, null);
    }

    @Transactional(readOnly = true)
    public ContextView read(String sessionId, Long userId, Long assistantId) {
        access.requireReadable(sessionId, userId);
        return view(sessionId, store.state(sessionId).orElse(null), userId, assistantId);
    }

    /** Use for default chat history/recovery so UI session filters retain inherited messages. */
    @Transactional(readOnly = true)
    public List<ContextMessage> activeMessageViews(String sessionId, Long userId) {
        return attachSegments(sessionId, displayAll(activeMessages(sessionId, userId), sessionId, userId));
    }

    @Transactional(readOnly = true)
    public Page page(String sessionId, Long userId, Long beforeId, int limit, Long expectedRevision, Long assistantId) {
        access.requireReadable(sessionId, userId);
        var state = store.state(sessionId).orElse(null);
        if (expectedRevision != null && expectedRevision != (state == null ? 0L : state.revision())) {
            throw BusinessException.coded(409, "CHAT_CONTEXT_CHANGED");
        }
        return window(sessionId, state, userId, beforeId, Math.max(1, Math.min(200, limit)), assistantId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireDeletableLocked(String sessionId) {
        if (store.hasRetainedHistory(sessionId)) {
            throw new BusinessException(409, "Session history is retained by a message context; archive it instead");
        }
        if (store.hasUnfinishedRun(sessionId)) throw new BusinessException(409, "Session has an unfinished run");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deleteContextLocked(String sessionId) {
        locked(sessionId);
        requireDeletableLocked(sessionId);
        store.deleteContext(sessionId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireBackgroundCompatibleLocked(String sessionId) {
        if (store.hasUnfinishedRun(sessionId)) throw new BusinessException(409, "Session has an unfinished run");
        if (store.hasChangedHistory(sessionId)) {
            throw new BusinessException(409, "Background history must be rebuilt for the active context");
        }
    }

    /** Joins the message insert transaction. Caller holds the session row lock and run lease. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void appendLocked(String sessionId, Long localMessageId) {
        AiChatSession session = locked(sessionId);
        if (!leases.isHeld(sessionId)) throw new IllegalStateException("Session mutation lease required");
        AiChatMessage message = messages.findById(localMessageId)
                .orElseThrow(() -> new BusinessException(404, "Message not found"));
        if (!sessionId.equals(message.getSessionId())) throw new BusinessException(409, "Message source mismatch");
        // Ordinary sessions keep their original storage until the first explicit context mutation.
        store.state(sessionId).ifPresent(state -> store.append(state, localMessageId, session.getUserId()));
    }

    public ContextView revert(String sessionId, RevertRequest request, Long userId, String sourceIp) {
        if (request == null) throw badRequest();
        validate(request.messageId(), request.expectedRevision());
        return mutate(sessionId, userId, () -> {
            State state = prepare(sessionId, request.expectedRevision(), userId);
            List<AiChatMessage> current = resolve(store.entries(sessionId, state.revision()), userId);
            int index = boundaryIndex(current, request.messageId());
            requireHumanBoundary(current.get(index));
            State next = store.advance(state, entries(current.subList(0, index)), state.revision(), userId, "REVERT");
            log(userId, "AI_CHAT_CONTEXT_REVERT", sessionId, "messageId=" + request.messageId(), sourceIp);
            return view(next, userId);
        });
    }

    public ContextView restore(String sessionId, RevisionRequest request, Long userId, String sourceIp) {
        if (request == null || request.expectedRevision() < 0) throw badRequest();
        return mutate(sessionId, userId, () -> {
            State state = prepare(sessionId, request.expectedRevision(), userId);
            if (state.restoreRevision() == null) throw new BusinessException(409, "No context to restore");
            State next = store.advance(state, store.entries(sessionId, state.restoreRevision()), null, userId, "RESTORE");
            log(userId, "AI_CHAT_CONTEXT_RESTORE", sessionId, "restoredRevision=" + state.restoreRevision(), sourceIp);
            return view(next, userId);
        });
    }

    /**
     * Finalize a revert without restoring it. Active context is unchanged; the reverted suffix
     * remains as immutable audit history and can no longer be brought back through restore.
     */
    public ContextView commit(String sessionId, RevisionRequest request, Long userId, String sourceIp) {
        if (request == null || request.expectedRevision() < 0) throw badRequest();
        return mutate(sessionId, userId, () -> {
            State state = prepare(sessionId, request.expectedRevision(), userId);
            if (state.restoreRevision() == null) throw new BusinessException(409, "No reverted context to commit");
            List<Entry> active = store.entries(sessionId, state.revision());
            State next = store.advance(state, active, null, userId, "COMMIT");
            log(userId, "AI_CHAT_CONTEXT_COMMIT", sessionId, "committedRevision=" + state.restoreRevision(), sourceIp);
            return view(next, userId);
        });
    }

    public ForkView fork(String sessionId, ForkRequest request, String idempotencyKey, Long userId, String sourceIp) {
        access.requireReadable(sessionId, userId);
        if (request == null || request.boundary() == null) throw badRequest();
        validate(request.messageId(), request.expectedRevision());
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{16,128}")) throw badRequest();
        String key = digest(idempotencyKey);
        String requestDigest = digest(sessionId + ":" + request.messageId() + ":" + request.boundary() + ":" + request.expectedRevision());
        try (var ignored = leases.acquire("fork-key:" + userId + ":" + key)) {
            return mutate(sessionId, userId, () -> {
                Optional<ForkKey> replay = store.forkKey(userId, key);
                if (replay.isPresent()) {
                    if (!replay.get().requestDigest().equals(requestDigest)) {
                        throw new BusinessException(409, "Fork idempotency request conflict");
                    }
                    State result = store.state(replay.get().resultSessionId()).orElseThrow();
                    access.requireReadable(result.sessionId(), userId);
                    // Return the original creation receipt even after the branch has progressed.
                    return new ForkView(result.sessionId(), 0, result.branchSourceSessionId(),
                            result.branchFromMessageId(), result.branchBoundary(), false);
                }
                State state = prepare(sessionId, request.expectedRevision(), userId);
                AiChatSession source = locked(sessionId);
                List<AiChatMessage> current = resolve(store.entries(sessionId, state.revision()), userId);
                int index = boundaryIndex(current, request.messageId());
                AiChatMessage selected = current.get(index);
                if (request.boundary() == Boundary.BEFORE) {
                    requireHumanBoundary(selected);
                } else {
                    // Only a final aggregated assistant, never a tool-call envelope or mid-turn assistant.
                    if (!"assistant".equals(selected.getRole()) || selected.getToolCallId() != null
                            || (index + 1 < current.size() && !"user".equals(current.get(index + 1).getRole()))) {
                        throw new BusinessException(400, "Fork requires a completed assistant turn");
                    }
                    index++;
                }
                var child = new AiChatSession();
                child.setId(UUID.randomUUID().toString());
                child.setUserId(userId);
                child.setTitle(source.getTitle());
                // Forks inherit the display state, never the source's in-flight title update.
                child.setTitlePending(source.isTitlePending());
                child.setProvider(source.getProvider());
                child.setWorkspaceClusterId(source.getWorkspaceClusterId());
                child.setResourceAgentId(source.getResourceAgentId());
                child.setReviewIncidentRef(source.getReviewIncidentRef());
                child.setMessageCount(index);
                // parentSessionId and agentName intentionally remain null: this is a user root.
                sessions.saveAndFlush(child);
                State result = new State(child.getId(), 0, null, sessionId, request.messageId(), request.boundary().name());
                store.initialize(result, entries(current.subList(0, index)), userId, "FORK");
                store.saveForkKey(userId, key, requestDigest, child.getId());
                log(userId, "AI_CHAT_CONTEXT_FORK", child.getId(), "sourceSessionId=" + sessionId
                        + ",messageId=" + request.messageId() + ",boundary=" + request.boundary(), sourceIp);
                return forkView(result);
            });
        }
    }

    private <T> T mutate(String sessionId, Long userId, Supplier<T> action) {
        access.requireReadable(sessionId, userId);
        try (var ignored = leases.acquire(sessionId)) {
            return transaction.execute(status -> {
                AiChatSession session = locked(sessionId);
                AiSessionAccess.requireUserWritable(session);
                AiSessionAccess.requireLegacyWritable(session);
                if (store.hasUnfinishedRun(sessionId)) throw new BusinessException(409, "Session has an unfinished run");
                return action.get();
            });
        }
    }

    private State prepare(String sessionId, long expected, long actor) {
        State state = store.state(sessionId).orElseGet(() -> initialize(locked(sessionId), actor));
        if (state.revision() != expected) throw new BusinessException(409, "Chat context revision conflict");
        return state;
    }

    private State initialize(AiChatSession session, long actor) {
        State state = new State(session.getId(), 0, null, null, null, null);
        store.initialize(state, entries(localHistory(session.getId())), actor, "INITIAL");
        return state;
    }

    private AiChatSession locked(String sessionId) {
        return sessions.findByIdForUpdate(sessionId).orElseThrow(() -> new BusinessException(404, "Session not found"));
    }

    private List<AiChatMessage> localHistory(String sessionId) {
        return messages.findBySessionIdOrderByCreatedAtAsc(sessionId).stream().sorted(
                Comparator.comparing(AiChatMessage::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(AiChatMessage::getId)).toList();
    }

    private List<AiChatMessage> resolve(List<Entry> entries, Long userId) {
        if (entries.isEmpty()) return List.of();
        access.requireReadableSources(entries.stream().map(Entry::sourceSessionId).distinct().toList(), userId);
        Map<Long, AiChatMessage> found = new HashMap<>();
        var ids = entries.stream().map(Entry::sourceMessageId).toList();
        for (int i = 0; i < ids.size(); i += 500) {
            messages.findAllById(ids.subList(i, Math.min(i + 500, ids.size())))
                    .forEach(message -> found.put(message.getId(), message));
        }
        List<AiChatMessage> result = new ArrayList<>();
        for (Entry entry : entries) {
            AiChatMessage message = found.get(entry.sourceMessageId());
            if (message == null || !entry.sourceSessionId().equals(message.getSessionId())) {
                throw new BusinessException(409, "Chat context source is unavailable");
            }
            result.add(message);
        }
        return List.copyOf(result);
    }

    private ContextView view(State state, Long userId) {
        return view(state.sessionId(), state, userId, null);
    }

    private ContextView view(String sessionId, State state, Long userId, Long assistantId) {
        Page active = window(sessionId, state, userId, null, 50, assistantId);
        boolean restore = state != null && state.restoreRevision() != null;
        var reverted = restore ? hydrate(sessionId, userId,
                store.window(sessionId, state.restoreRevision(), state.revision(), null, 50)) : List.<ContextMessage>of();
        return new ContextView(sessionId, active.revision(), state == null ? null : state.branchSourceSessionId(),
                state == null ? null : state.branchFromMessageId(), state == null ? null : state.branchBoundary(),
                restore, active.items(), reverted, false, active.hasMore(), active.nextBeforeId(), assistantId,
                active.assistantState(), active.appendBaseRevision());
    }

    private Page window(String session, State state, Long userId, Long beforeId, int limit, Long assistantId) {
        Long revision = state == null ? null : state.revision();
        var rows = store.window(session, revision, null, beforeId, limit + 1);
        boolean more = rows.size() > limit;
        var items = hydrate(session, userId, more ? rows.subList(0, limit) : rows);
        AssistantState membership = null;
        if (assistantId != null) {
            boolean present = items.stream().anyMatch(item -> assistantId.equals(item.getId()) && "assistant".equals(item.getRole()));
            if (present || store.containsAssistant(session, revision, assistantId)) membership = AssistantState.ACTIVE;
            else if (state != null && state.restoreRevision() != null
                    && store.containsAssistant(session, state.restoreRevision(), assistantId)) membership = AssistantState.REVERTED;
            else membership = AssistantState.ABSENT;
        }
        return new Page(items, state == null ? 0 : state.revision(), more, more ? items.get(0).getId() : null,
                state != null, membership, state == null ? null : store.appendBaseRevision(state));
    }

    private List<ContextMessage> hydrate(String session, Long userId, List<ChatHistoryWindow.Row> rows) {
        if (rows.isEmpty()) return List.of();
        List<Entry> entries = new ArrayList<>(rows.size());
        for (int i = rows.size() - 1; i >= 0; i--) entries.add(rows.get(i).entry());
        var items = displayAll(resolve(entries, userId), session, userId);
        for (int i = 0; i < items.size(); i++) items.get(i).contextOrdinal = rows.get(rows.size() - 1 - i).ordinal();
        return attachSegments(session, items);
    }

    /** Ordered tool/text presentation is display-only and comes from durable server-owned run events. */
    private List<ContextMessage> attachSegments(String sessionId, List<ContextMessage> views) {
        // System prompts are model input, never conversation history.
        List<ContextMessage> visible = views.stream()
                .filter(view -> !"system".equals(view.getRole())).toList();
        if (visible.isEmpty()) return visible;
        var models = store.actualModels(sessionId, visible.stream()
                .filter(view -> "assistant".equals(view.getRole()) && sessionId.equals(view.getSourceSessionId()))
                .map(ContextMessage::getId).filter(Objects::nonNull).toList());
        List<Long> fallbackIds = new ArrayList<>();
        for (ContextMessage view : visible) {
            if (!"assistant".equals(view.getRole()) || view.getId() == null) continue;
            view.setActualModel(models.get(view.getId()));
            var persisted = com.easyshell.server.ai.service.ChatMessageServerSegments
                    .readServerSegments(view.getProcessData());
            if (!persisted.isEmpty()) {
                view.setSegments(persisted);
                if (persisted.stream().anyMatch(segment -> "askUser".equals(segment.getToolName())
                        && segment.getQuestionId() == null)) fallbackIds.add(view.getId());
            } else {
                fallbackIds.add(view.getId());
            }
        }
        if (chatRuns == null || fallbackIds.isEmpty()) return visible;
        try {
            var runs = chatRuns.finalized(sessionId, fallbackIds);
            var segmentsByMessage = ChatRunSegments.byMessage(runs);
            for (ContextMessage view : visible) {
                if (!"assistant".equals(view.getRole()) || view.getId() == null) continue;
                if (view.getSegments() == null) {
                    var ordered = segmentsByMessage.get(view.getId());
                    if (ordered != null) view.setSegments(ordered);
                } else {
                    for (AiChatRuns.Snapshot run : runs) {
                        if (view.getId().equals(run.assistantMessageId())) {
                            ChatRunSegments.attachQuestionLinks(run, view.getSegments());
                        }
                    }
                }
            }
        } catch (RuntimeException unavailable) {
            // Presentation never blocks the authorized message list.
        }
        return visible;
    }

    private List<ContextMessage> displayAll(List<AiChatMessage> messages, String contextSessionId, Long userId) {
        java.util.Map<Long, List<com.easyshell.server.ai.attachment.AttachmentService.Metadata>> byMessage =
                new java.util.HashMap<>();
        messages.stream().collect(java.util.stream.Collectors.groupingBy(
                        message -> message.getSessionId() == null ? contextSessionId : message.getSessionId()))
                .forEach((sourceSession, group) -> byMessage.putAll(attachments.metadataForMessages(
                        sourceSession, group.stream().map(AiChatMessage::getId)
                                .filter(java.util.Objects::nonNull).toList(), userId)));
        var launches = store.launches(entries(messages.stream().filter(message -> "user".equals(message.getRole())
                && message.getId() != null).toList()));
        return messages.stream().map(message -> display(message, contextSessionId,
                "user".equals(message.getRole()) && message.getId() != null
                        ? launches.get(new Entry(message.getSessionId(), message.getId())) : null,
                byMessage.getOrDefault(message.getId(), List.of()))).toList();
    }

    private ContextMessage display(AiChatMessage message, String contextSessionId, AiMessageContextRepository.Launch launch,
                                   List<com.easyshell.server.ai.attachment.AttachmentService.Metadata> metadata) {
        var result = new ContextMessage(message.getSessionId());
        result.setId(message.getId()); result.setSessionId(contextSessionId);
        result.setCreatedAt(com.easyshell.server.ai.service.ChatTimestamps.toOffsetIso(message.getCreatedAt()));
        if (launch != null) {
            result.setRole(AiChatMessage.BACKGROUND);
            result.setTaskOrigin(launch.origin());
            result.setContent(launch.content(message.getContent()));
            return result;
        }
        result.setRole(message.getRole()); result.setContent(message.getContent());
        result.setToolName(message.getToolName()); result.setProcessData(message.getProcessData());
        result.setServerToolResultsJson(message.getServerToolResultsJson());
        result.setServerTargetRefsJson(message.getServerTargetRefsJson());
        result.setAttachments(metadata);
        return result;
    }

    private static List<Entry> entries(List<AiChatMessage> messages) {
        return messages.stream().map(message -> new Entry(message.getSessionId(), message.getId())).toList();
    }

    private void requireHumanBoundary(AiChatMessage message) {
        if (!"user".equals(message.getRole()) || !store.launches(List.of(
                new Entry(message.getSessionId(), message.getId()))).isEmpty()) throw badRequest();
    }

    private static int boundaryIndex(List<AiChatMessage> messages, long messageId) {
        for (int i = 0; i < messages.size(); i++) if (messages.get(i).getId() == messageId) return i;
        throw new BusinessException(404, "Message is not in the active context");
    }

    private void log(long actor, String action, String sessionId, String detail, String ip) {
        audit.logSync(actor, null, action, "ai_chat_session", sessionId,
                detail + ",externalOperationsReverted=false", ip, "success");
    }

    private static ForkView forkView(State state) {
        return new ForkView(state.sessionId(), state.revision(), state.branchSourceSessionId(),
                state.branchFromMessageId(), state.branchBoundary(), false);
    }
    private static void validate(long messageId, long revision) {
        if (messageId <= 0 || revision < 0) throw badRequest();
    }
    private static BusinessException badRequest() { return new BusinessException(400, "Invalid chat context request"); }
    private static String digest(String input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
