package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * Session organization only. Call initialization before the session's first save.
 * Every execution must independently capture/revalidate its trusted target scope;
 * workspace membership must never widen a resource binding or inherited scope.
 */
@Service
@RequiredArgsConstructor
public class AiSessionWorkspaceService {
    private final AiChatSessionRepository sessions;
    private final ClusterRepository clusters;
    private final LiteUserAccess users;

    /** New user-created roots can belong to any existing cluster, or global (null). */
    @Transactional(readOnly = true)
    public void initializeRoot(AiChatSession session, Long workspaceClusterId, Long userId) {
        users.requireActive(userId);
        requireNew(session);
        if (session.getParentSessionId() != null) {
            throw new BusinessException(409, "Child workspace must be inherited");
        }
        validateId(workspaceClusterId);
        if (workspaceClusterId != null && !clusters.existsById(workspaceClusterId)) {
            throw new BusinessException(404, "Workspace cluster not found");
        }
        requireCompatibleValue(session, workspaceClusterId);
        session.setWorkspaceClusterId(workspaceClusterId);
    }

    /** Trusted delegation calls this with the parent loaded in its creation transaction.
     * Do not re-resolve the cluster: even a deleted workspace retains its historical identity. */
    public void inheritFromParent(AiChatSession child, AiChatSession parent) {
        requireNew(child);
        if (parent.getId() == null || !parent.getId().equals(child.getParentSessionId())) {
            throw new BusinessException(409, "Workspace parent does not match child");
        }
        requireCompatibleValue(child, parent.getWorkspaceClusterId());
        child.setWorkspaceClusterId(parent.getWorkspaceClusterId());
    }

    /** Null on an existing-session request means omitted, never move-to-global.
     * No live-cluster lookup: history and execution qualification are separate concerns. */
    public void requireCompatible(AiChatSession session, Long requestedWorkspaceClusterId, Long userId) {
        users.requireActive(userId);
        validateId(requestedWorkspaceClusterId);
        if (requestedWorkspaceClusterId != null
                && !Objects.equals(session.getWorkspaceClusterId(), requestedWorkspaceClusterId)) {
            throw new BusinessException(409, "Session workspace cannot be changed");
        }
    }

    /** Lite users share history. Null selects global sessions; deleted clusters remain readable. */
    @Transactional(readOnly = true)
    public List<AiChatSession> listWorkspace(Long workspaceClusterId, Long userId) {
        users.requireActive(userId);
        validateId(workspaceClusterId);
        return sessions.findByWorkspaceClusterIdOrderByUpdatedAtDesc(workspaceClusterId);
    }

    private void requireCompatibleValue(AiChatSession session, Long workspaceClusterId) {
        if (session.getWorkspaceClusterId() != null
                && !Objects.equals(session.getWorkspaceClusterId(), workspaceClusterId)) {
            throw new BusinessException(409, "Session workspace cannot be changed");
        }
    }

    private void requireNew(AiChatSession session) {
        if (session.getId() != null && sessions.existsById(session.getId())) {
            throw new BusinessException(409, "Session workspace cannot be changed");
        }
    }

    private void validateId(Long workspaceClusterId) {
        if (workspaceClusterId != null && workspaceClusterId <= 0) {
            throw new BusinessException(400, "Invalid workspaceClusterId");
        }
    }
}
