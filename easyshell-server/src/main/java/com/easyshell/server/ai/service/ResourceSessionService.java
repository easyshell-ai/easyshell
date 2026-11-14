package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatSessionDetailVO;
import com.easyshell.server.ai.model.vo.AiChatSessionVO;
import com.easyshell.server.ai.model.vo.ResourceAgentVO;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceQualification.ResourceState;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ResourceSessionService {
    private final ResourceAgentService resources;
    private final AiChatSessionRepository sessions;
    private final LiteUserAccess users;
    private final AiSessionAccess access;

    public AiChatSessionDetailVO create(String resourceAgentId, String title,
                                        Authentication authentication, String sourceIp) {
        var user = users.requireActive(authentication);
        requireBindingId(resourceAgentId);
        if (title == null || title.isBlank() || title.length() > 128) {
            throw new BusinessException(400, "Session title is required and must not exceed 128 characters");
        }
        return resources.withCurrentResource(resourceAgentId, authentication, sourceIp, identity -> {
            // Empty clusters have a present scope with zero hosts. This grants no execution authority.
            if (identity.qualification().resourceState() != ResourceState.ACTIVE || identity.scope().isEmpty()) {
                throw new BusinessException(409, "Resource identity is unavailable for new sessions");
            }
            AiChatSession session = new AiChatSession();
            session.setId("chat_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            session.setResourceAgentId(identity.id());
            session.setUserId(user.getId());
            session.setTitle(title);
            session.setProvider("default");
            session = sessions.saveAndFlush(session);
            return new AiChatSessionDetailVO(AiChatService.toSessionVO(session), ResourceAgentVO.from(identity));
        });
    }

    public List<AiChatSessionVO> list(String resourceAgentId, Authentication authentication, String sourceIp) {
        users.requireActive(authentication);
        requireBindingId(resourceAgentId);
        resources.read(resourceAgentId, authentication, sourceIp);
        return sessions.findByResourceAgentIdOrderByUpdatedAtDesc(resourceAgentId).stream()
                .filter(session -> session.getMode() == com.easyshell.server.ai.team.entity.TeamTypes.SessionMode.DIRECT
                        && session.getTeamSchemaVersion() == null && session.getTeamEnabledAt() == null)
                .map(AiChatService::toSessionVO).toList();
    }

    public AiChatSessionDetailVO detail(String sessionId, Authentication authentication, String sourceIp) {
        var user = users.requireActive(authentication);
        var session = access.requireReadable(sessionId, user.getId());
        var identity = session.getResourceAgentId() == null ? null
                : ResourceAgentVO.from(resources.read(session.getResourceAgentId(), authentication, sourceIp));
        return new AiChatSessionDetailVO(AiChatService.toSessionVO(session), identity);
    }

    private void requireBindingId(String id) {
        if (id == null || id.isBlank() || id.length() > 64) {
            throw new BusinessException(400, "Invalid resourceAgentId");
        }
    }
}
