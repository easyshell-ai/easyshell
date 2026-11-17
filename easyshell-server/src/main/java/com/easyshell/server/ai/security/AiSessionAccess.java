package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceQualification.ResourceState;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/** Session bindings are authoritative in storage; Lite users share historical access. */
@Component
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AiSessionAccess {
    private final AiChatSessionRepository sessions;
    private final LiteUserAccess users;
    private final ResourceAgentService resources;

    /** Compatibility for historical-access/P1 tests; resource chat remains closed without domain. */
    public AiSessionAccess(AiChatSessionRepository sessions, LiteUserAccess users) {
        this(sessions, users, null);
    }

    public ChatAdmission requireChatContext(String sessionId, String requestedBinding,
                                             List<String> targetAgentIds, Long userId, String sourceIp) {
        users.requireActive(userId);
        validateRequestedBinding(requestedBinding);
        if (sessionId == null || sessionId.isBlank()) {
            if (requestedBinding != null) throw unavailable();
            return new ChatAdmission.GlobalChat(null);
        }
        AiChatSession session = load(sessionId);
        requireUserWritable(session);
        requireLegacyWritable(session);
        if (requestedBinding != null && !requestedBinding.equals(session.getResourceAgentId())) {
            throw new BusinessException(409, "Session resource binding cannot be changed");
        }
        if (session.getResourceAgentId() == null) return new ChatAdmission.GlobalChat(session);
        if (targetAgentIds != null) {
            throw new BusinessException(400, "Bound chat does not accept targetAgentIds");
        }
        if (resources == null) throw unavailable();
        var identity = resources.readForUserId(session.getResourceAgentId(), userId, sourceIp);
        if (!session.getResourceAgentId().equals(identity.id())
                || identity.qualification().resourceState() != ResourceState.ACTIVE
                || !identity.qualification().conversationAvailable() || identity.scope().isEmpty()) {
            throw unavailable();
        }
        var scope = identity.scope().orElseThrow();
        if (!identity.id().equals(scope.resourceAgentId()) || identity.resourceType() != scope.resourceType()
                || !Objects.equals(identity.resourceId(), scope.resourceId())
                || identity.resourceGeneration() != scope.resourceGeneration()
                || !Objects.equals(userId, scope.userId()) || !Objects.equals(sourceIp, scope.sourceIp())) {
            throw unavailable();
        }
        return new ChatAdmission.BoundChat(session,
                new AiToolContext(userId, sourceIp, session.getId(), new AiToolContext.Resource(scope)));
    }

    /** Recheck the original scope; never adopt a fresh, potentially larger resource resolution. */
    public ChatAdmission revalidateChatContext(ChatAdmission admitted, Long userId, String sourceIp) {
        users.requireActive(userId);
        if (admitted == null) throw unavailable();
        if (admitted instanceof ChatAdmission.GlobalChat global) {
            if (global.session() == null) return new ChatAdmission.GlobalChat(null);
            return new ChatAdmission.GlobalChat(requireRunnable(global.session().getId(), userId));
        }
        var bound = (ChatAdmission.BoundChat) admitted;
        var context = bound.context();
        if (!Objects.equals(userId, context.userId()) || !Objects.equals(sourceIp, context.sourceIp())) {
            throw unavailable();
        }
        var frozen = ((AiToolContext.Resource) context.scope()).value();
        AiChatSession session = load(context.sessionId());
        requireUserWritable(session);
        requireLegacyWritable(session);
        if (!Objects.equals(session.getResourceAgentId(), frozen.resourceAgentId())) throw unavailable();
        if (resources == null) throw unavailable();
        var identity = resources.readForUserId(frozen.resourceAgentId(), userId, sourceIp);
        if (!Objects.equals(identity.id(), frozen.resourceAgentId())
                || identity.resourceType() != frozen.resourceType()
                || !Objects.equals(identity.resourceId(), frozen.resourceId())
                || identity.resourceGeneration() != frozen.resourceGeneration()
                || identity.qualification().resourceState() != ResourceState.ACTIVE
                || !identity.qualification().conversationAvailable()) throw unavailable();
        var current = resources.revalidateReadScope(frozen);
        if (!frozen.equals(current)) throw unavailable();
        return new ChatAdmission.BoundChat(session, context);
    }

    private void validateRequestedBinding(String requestedBinding) {
        if (requestedBinding != null && (requestedBinding.isBlank() || requestedBinding.length() > 64)) {
            throw new BusinessException(400, "Invalid resourceAgentId");
        }
    }

    public AiChatSession requireReadable(String sessionId, Long userId) {
        users.requireActive(userId);
        return load(sessionId);
    }

    /** Explicit stop needs an active account and the stored target, even for archived/bound children.
     * Cancellation removes work; it must not depend on current execution qualification. */
    public AiChatSession requireCancellation(String sessionId, Long userId) {
        return requireReadable(sessionId, userId);
    }

    /** User message/plan/edit admission; never use this guard for explicit stop or cancel. */
    public AiChatSession requireRunnable(String sessionId, Long userId) {
        AiChatSession session = requireReadable(sessionId, userId);
        requireUserWritable(session);
        requireLegacyWritable(session);
        requireUnbound(session);
        return session;
    }

    public AiChatSession requireChat(String sessionId, String requestedBinding, Long userId) {
        users.requireActive(userId);
        validateRequestedBinding(requestedBinding);
        if (sessionId == null || sessionId.isBlank()) {
            if (requestedBinding != null) throw unavailable();
            return null;
        }
        AiChatSession session = load(sessionId);
        requireUserWritable(session);
        if (requestedBinding != null && !requestedBinding.equals(session.getResourceAgentId())) {
            throw new BusinessException(409, "Session resource binding cannot be changed");
        }
        requireUnbound(session);
        return session;
    }

    /** Background work must re-read the binding, independently of its trigger or actor. */
    public AiChatSession requireBackgroundRunnable(String sessionId) {
        AiChatSession session = load(sessionId);
        requireUnbound(session);
        return session;
    }

    private AiChatSession load(String sessionId) {
        return sessions.findById(sessionId)
                .orElseThrow(() -> new BusinessException(404, "Session not found"));
    }

    private void requireUnbound(AiChatSession session) {
        requireLegacyWritable(session);
        if (session.getResourceAgentId() != null) throw unavailable();
    }

    /** User admission only: delegated children remain readable and writable by trusted internal producers. */
    public static void requireUserWritable(AiChatSession session) {
        if (session.getParentSessionId() != null) {
            throw new ChatAdmissionRejection(409, "Child session is read-only");
        }
    }

    public static boolean isLegacyWritable(AiChatSession session) {
        return session != null
                && session.getArchivedAt() == null;
    }

    public static void requireLegacyWritable(AiChatSession session) {
        if (!isLegacyWritable(session)) throw new ChatAdmissionRejection(409, "Legacy session operation unavailable");
    }

    private BusinessException unavailable() {
        return new ChatAdmissionRejection(409, "Resource agent conversation is not available");
    }
}
