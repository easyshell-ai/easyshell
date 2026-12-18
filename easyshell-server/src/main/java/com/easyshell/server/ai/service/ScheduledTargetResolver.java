package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.service.TargetExpansion;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** Shared target resolution for SCRIPT and typed SECURITY_SCAN schedules. */
@Service
@RequiredArgsConstructor
public class ScheduledTargetResolver {
    private final ClusterAgentRepository clusterAgentRepository;
    private final AgentTagRepository agentTagRepository;

    public List<String> resolve(AiScheduledTask task) {
        String[] ids = task.getTargetIds().split(",");

        return switch (task.getTargetType()) {
            case "agent" -> Arrays.stream(ids)
                    .map(String::trim)
                    .filter(id -> !id.isEmpty())
                    .collect(Collectors.toList());

            case "cluster" -> TargetExpansion.expand(parentIds(ids), clusterAgentRepository::findOnlineTargetMembers);
            case "tag" -> TargetExpansion.expand(parentIds(ids), agentTagRepository::findOnlineTargetMembers);

            default -> List.of();
        };
    }

    private static List<Long> parentIds(String[] values) {
        var ids = new ArrayList<Long>();
        for (String value : values) {
            String id = value.trim();
            if (id.isEmpty()) continue;
            try {
                ids.add(Long.parseLong(id));
            } catch (NumberFormatException ignored) {
                // Legacy schedules skip malformed entries without discarding valid neighbors.
            }
        }
        return ids;
    }
}
