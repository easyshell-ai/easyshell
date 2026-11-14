package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Function;

/** Local DB writes only: no model, dispatch or vector calls inside the session lock. */
@Service
@RequiredArgsConstructor
public class AiLegacySessionWriter {
    private final AiChatSessionRepository sessions;
    private final AiChatMessageRepository messages;

    @Transactional
    public void saveMessage(String sessionId, String role, String content, String toolCallId, String toolName) {
        saveMessageWithTrustedResults(sessionId, role, content, toolCallId, toolName, java.util.List.of());
    }

    @Transactional
    public void saveMessageWithTrustedResults(String sessionId, String role, String content,
            String toolCallId, String toolName,
            java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> trustedResults) {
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
        message.setServerToolResultsJson(com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult
                .writeServerColumn(trustedResults));
        messages.save(message);
        if ("assistant".equals(role)) {
            session.setMessageCount(Math.toIntExact(messages.countBySessionId(sessionId)));
            sessions.save(session);
        }
    }

    @Transactional
    public <T> T commitBackground(String sessionId, Function<AiChatSession, T> write) {
        return write.apply(locked(sessionId, true));
    }

    @Transactional
    public void saveProcessData(String sessionId, Long messageId, String processData) {
        locked(sessionId, true);
        AiChatMessage message = messages.findById(messageId)
                .orElseThrow(() -> new BusinessException(404, "Assistant message not found"));
        if (!sessionId.equals(message.getSessionId()) || !"assistant".equals(message.getRole())) {
            throw new BusinessException(409, "Assistant message does not match session");
        }
        message.setProcessData(processData);
        messages.save(message);
    }

    @Transactional
    public void deleteSession(String sessionId, Runnable requireInactive) {
        AiChatSession session = locked(sessionId, true);
        requireInactive.run();
        messages.deleteBySessionId(sessionId);
        sessions.delete(session);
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
