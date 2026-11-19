package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Platform-side host/agent retirement. Remote agent files are deliberately not touched. */
@Service
@RequiredArgsConstructor
public class HostLifecycleService {
    private final AgentRepository agents;
    private final AgentTagRepository agentTags;
    private final MetricSnapshotRepository metrics;
    private final HostIdentityService identities;
    private final UserRepository users;
    private final AuditLogService audit;

    @Transactional
    public Agent removeHost(String agentId, Long actorId, String actorName) {
        var user = users.findById(actorId)
                .filter(candidate -> Integer.valueOf(1).equals(candidate.getStatus()))
                .orElseThrow(() -> new BusinessException(403, "Active user required"));
        var identity = identities.lock(agentId);
        Agent agent = agents.findById(agentId)
                .orElseThrow(() -> new BusinessException(404, "Agent not found: " + agentId));
        agentTags.findByAgentId(agentId).forEach(agentTags::delete);
        metrics.deleteByAgentId(agentId);
        agents.deleteById(agentId);
        identities.retire(identity);
        audit.logSync(actorId, actorName == null || actorName.isBlank() ? user.getUsername() : actorName,
                "DELETE_HOST", "agent", agentId, "Host record retired", null, "success");
        return agent;
    }
}
