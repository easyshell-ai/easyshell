package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.ChatMessageServerSegments;
import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Function;

/** Local DB writes only: no model, dispatch or vector calls inside the session lock. */
@Service
public class AiLegacySessionWriter {
    private final AiChatSessionRepository sessions;
    private final AiChatMessageRepository messages;
    private final com.easyshell.server.ai.attachment.AttachmentService attachments;
    private final com.easyshell.server.ai.context.AiMessageContextService contexts;
    private final com.easyshell.server.ai.context.SessionMutationLease leases;
    private ShellInvocationService shellInvocations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setShellInvocations(ShellInvocationService shellInvocations) { this.shellInvocations = shellInvocations; }

    @org.springframework.beans.factory.annotation.Autowired
    public AiLegacySessionWriter(AiChatSessionRepository sessions, AiChatMessageRepository messages,
            com.easyshell.server.ai.attachment.AttachmentService attachments,
            com.easyshell.server.ai.context.AiMessageContextService contexts,
            com.easyshell.server.ai.context.SessionMutationLease leases) {
        this.sessions = sessions;
        this.messages = messages;
        this.attachments = attachments;
        this.contexts = contexts;
        this.leases = leases;
    }

    public AiLegacySessionWriter(AiChatSessionRepository sessions, AiChatMessageRepository messages,
            com.easyshell.server.ai.attachment.AttachmentService attachments) {
        this(sessions, messages, attachments, null, null);
    }

    /** Compatibility for callers which only write assistant/background messages. */
    public AiLegacySessionWriter(AiChatSessionRepository sessions, AiChatMessageRepository messages) {
        this(sessions, messages, null);
    }

    /** Binding failure rolls back the inserted user message; no model call belongs in this transaction. */
    @Transactional
    public AiChatMessage saveUserMessage(String sessionId, String originalContent,
            java.util.List<String> attachmentIds, Long userId) {
        return saveUserMessage(sessionId, originalContent, attachmentIds, userId, null);
    }

    /** Server capture only: null means uncaptured; an empty list means explicitly accepted no targets. */
    @Transactional
    public AiChatMessage saveUserMessage(String sessionId, String originalContent,
            java.util.List<String> attachmentIds, Long userId,
            java.util.List<com.easyshell.server.ai.model.vo.ChatTargetRef> trustedRefs) {
        String refsJson = com.easyshell.server.ai.model.vo.ChatTargetRef.writeServerColumn(trustedRefs);
        AiChatSession session = locked(sessionId, false);
        AiSessionAccess.requireUserWritable(session);
        if (attachments == null) {
            if (attachmentIds != null && !attachmentIds.isEmpty()) {
                throw new IllegalStateException("Attachment service unavailable");
            }
        } else {
            attachments.resolveForChat(attachmentIds, sessionId, userId);
        }
        AiChatMessage message = new AiChatMessage();
        message.setSessionId(sessionId);
        message.setRole("user");
        message.setContent(originalContent);
        message.setServerTargetRefsJson(refsJson);
        messages.saveAndFlush(message);
        if (attachments != null) attachments.bindToMessage(attachmentIds, sessionId, message.getId(), userId);
        if (contexts != null) contexts.appendLocked(sessionId, message.getId());
        return message;
    }

    @Transactional
    public void saveMessage(String sessionId, String role, String content, String toolCallId, String toolName) {
        saveMessageWithTrustedResults(sessionId, role, content, toolCallId, toolName, java.util.List.of());
    }

    /** The dispatcher owns the locked queue claim and commits its acknowledgement with this message. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public AiChatMessage appendBackgroundReport(String sessionId, String content, String references) {
        reserveTransaction(sessionId);
        return insertMessage(sessionId, AiChatMessage.BACKGROUND, content, null, null, java.util.List.of(), references);
    }

    @Transactional
    public AiChatMessage saveMessageWithTrustedResults(String sessionId, String role, String content,
            String toolCallId, String toolName,
            java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> trustedResults) {
        reserveTransaction(sessionId);
        return insertMessage(sessionId, role, content, toolCallId, toolName, trustedResults);
    }

    /** Trusted run finalizer only: caller already owns the prepare-to-finalized lease. */
    @Transactional
    public AiChatMessage saveRunMessageWithTrustedResults(String sessionId, String role, String content,
            String toolCallId, String toolName,
            java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> trustedResults) {
        return saveRunMessageWithTrustedResults(sessionId, role, content, toolCallId, toolName, trustedResults, null);
    }

    /** Trusted run finalizer / steer-boundary sealer: caller already owns the session lease. */
    @Transactional
    public AiChatMessage saveRunMessageWithTrustedResults(String sessionId, String role, String content,
            String toolCallId, String toolName,
            java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> trustedResults,
            String processData) {
        if (leases != null && !leases.isHeld(sessionId)) throw new IllegalStateException("Run lease required");
        AiChatMessage saved = insertMessage(sessionId, role, content, toolCallId, toolName, trustedResults, processData);
        if (shellInvocations != null && "assistant".equals(role)) {
            shellInvocations.bindAssistantMessage(sessionId, saved.getId(),
                    ChatMessageServerSegments.readServerSegments(processData));
        }
        return saved;
    }

    private AiChatMessage insertMessage(String sessionId, String role, String content, String toolCallId,
            String toolName, java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> trustedResults) {
        return insertMessage(sessionId, role, content, toolCallId, toolName, trustedResults, null);
    }

    private AiChatMessage insertMessage(String sessionId, String role, String content, String toolCallId,
            String toolName, java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> trustedResults,
            String processData) {
        AiChatSession session = locked(sessionId, false);
        if (trustedResults == null || (!trustedResults.isEmpty() && (!"assistant".equals(role)
                || session.getResourceAgentId() != null))) {
            throw new BusinessException(409, "Trusted results require a global assistant message");
        }
        AiChatMessage message = new AiChatMessage();
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(content);
        message.setToolCallId(toolCallId);
        message.setToolName(toolName);
        if (processData != null && !processData.isBlank()) {
            message.setProcessData(processData);
        }
        message.setServerToolResultsJson(com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult
                .writeServerColumn(trustedResults));
        messages.save(message);
        if (contexts != null) {
            messages.flush();
            contexts.appendLocked(sessionId, message.getId());
        }
        if ("assistant".equals(role) || AiChatMessage.BACKGROUND.equals(role)) {
            session.setMessageCount(Math.toIntExact(messages.countBySessionId(sessionId)));
            sessions.save(session);
        }
        return message;
    }

    @Transactional
    public <T> T commitBackground(String sessionId, Function<AiChatSession, T> write) {
        reserveTransaction(sessionId);
        AiChatSession session = locked(sessionId, true);
        if (contexts != null) contexts.requireBackgroundCompatibleLocked(sessionId);
        return write.apply(session);
    }

    @Transactional
    public void saveProcessData(String sessionId, Long messageId, String processData) {
        reserveTransaction(sessionId);
        locked(sessionId, true);
        AiChatMessage message = messages.findById(messageId)
                .orElseThrow(() -> new BusinessException(404, "Assistant message not found"));
        if (!sessionId.equals(message.getSessionId()) || !"assistant".equals(message.getRole())) {
            throw new BusinessException(409, "Assistant message does not match session");
        }
        message.setProcessData(com.easyshell.server.ai.service.ChatMessageServerSegments
                .mergeClientProcessData(message.getProcessData(), processData));
        messages.save(message);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void deleteSession(String sessionId, Runnable requireInactive) {
        AiChatSession session = locked(sessionId, true);
        requireInactive.run();
        if (contexts != null) contexts.deleteContextLocked(sessionId);
        if (attachments != null) attachments.releaseSessionLocked(sessionId);
        messages.deleteBySessionId(sessionId);
        sessions.delete(session);
        if (contexts != null) sessions.flush();
    }

    /** Register release after commit/rollback, never before the proxy commits this transaction. */
    private void reserveTransaction(String sessionId) {
        if (leases == null) return; // Compatibility constructors for isolated legacy tests only.
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Writer transaction synchronization required");
        }
        var lease = leases.acquire(sessionId);
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { lease.close(); }
                });
    }

    private AiChatSession locked(String id, boolean background) {
        AiChatSession session = sessions.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(404, "Session not found"));
        AiSessionAccess.requireLegacyWritable(session);
        if (background && session.getResourceAgentId() != null) {
            throw new BusinessException(409, "Resource background generation unavailable");
        }
        return session;
    }
}
