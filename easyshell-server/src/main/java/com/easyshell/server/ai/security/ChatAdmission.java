package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.tool.scope.AiToolContext;

import java.util.Objects;

/** Internal chat-only admission. Neither variant grants execution authority. */
public sealed interface ChatAdmission permits ChatAdmission.GlobalChat, ChatAdmission.BoundChat {
    AiChatSession session();

    /** A null session means a new ordinary conversation, not a missing resource scope. */
    record GlobalChat(AiChatSession session) implements ChatAdmission {
        public GlobalChat {
            if (session != null) AiSessionAccess.requireLegacyWritable(session);
            if (session != null && session.getResourceAgentId() != null) {
                throw new IllegalArgumentException("Global chat cannot contain a resource binding");
            }
        }
    }

    record BoundChat(AiChatSession session, AiToolContext context) implements ChatAdmission {
        public BoundChat {
            Objects.requireNonNull(session);
            AiSessionAccess.requireLegacyWritable(session);
            Objects.requireNonNull(context);
            if (!(context.scope() instanceof AiToolContext.Resource resource)
                    || !Objects.equals(session.getId(), context.sessionId())
                    || !Objects.equals(session.getResourceAgentId(), resource.value().resourceAgentId())) {
                throw new IllegalArgumentException("Bound chat requires matching session and resource context");
            }
        }
    }
}
