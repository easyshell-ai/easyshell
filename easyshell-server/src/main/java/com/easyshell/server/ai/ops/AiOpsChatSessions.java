package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.capability.SessionToolBindings;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.AiSessionWorkspaceService;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
@RequiredArgsConstructor
class AiOpsChatSessions {
    private final AiChatSessionRepository sessions;
    private final AiSessionWorkspaceService workspaces;
    private final SessionToolBindings bindings;

    void reserveConfiguration(String session, AiOpsStore.PlanRow plan, OpsStartOrigin origin,
                              boolean hosts, boolean probes) {
        ensure(session, plan.actorId(), plan.definition().name(), false);
        bindings.open(session, ConfigurationTools.initial(plan, origin, hosts, probes));
    }

    void ensure(String id, long actorId, String planName, boolean investigation) {
        var existing = sessions.findById(id).orElse(null);
        if (existing != null) {
            if (!Objects.equals(existing.getUserId(), actorId)) {
                throw new BusinessException(409, "AI_OPS_SESSION_OWNER_MISMATCH");
            }
            return;
        }
        var session = new AiChatSession();
        session.setId(id);
        session.setUserId(actorId);
        String title = (investigation ? "Operations incident investigation: " : "Operations plan configuration: ") + planName;
        int end = title.offsetByCodePoints(0, Math.min(128, title.codePointCount(0, title.length())));
        session.setTitle(title.substring(0, end));
        session.setProvider("default");
        workspaces.initializeRoot(session, null, actorId);
        sessions.saveAndFlush(session);
    }
}
