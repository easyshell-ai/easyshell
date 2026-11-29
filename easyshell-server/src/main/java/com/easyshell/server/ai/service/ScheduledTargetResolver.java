package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** Shared target resolution for SCRIPT and typed SECURITY_SCAN schedules. */
@Service
@RequiredArgsConstructor
public class ScheduledTargetResolver {
    private final AgentRepository agentRepository;
    private final ClusterAgentRepository clusterAgentRepository;
    private final AgentTagRepository agentTagRepository;

    public List<String> resolve(AiScheduledTask task) {
        String[] ids = task.getTargetIds().split(",");

        return switch (task.getTargetType()) {
            case "agent" -> Arrays.stream(ids)
                    .map(String::trim)
                    .filter(id -> !id.isEmpty())
                    .collect(Collectors.toList());

            case "cluster" -> Arrays.stream(ids)
                    .map(String::trim)
                    .filter(id -> !id.isEmpty())
                    .flatMap(id -> {
                        try {
                            return clusterAgentRepository.findByClusterId(Long.parseLong(id)).stream()
                                    .map(ca -> ca.getAgentId())
                                    .filter(agentId -> agentRepository.findById(agentId)
                                            .map(a -> a.getStatus() == 1).orElse(false));
                        } catch (NumberFormatException e) {
                            return java.util.stream.Stream.empty();
                        }
                    })
                    .distinct()
                    .collect(Collectors.toList());

            case "tag" -> Arrays.stream(ids)
                    .map(String::trim)
                    .filter(id -> !id.isEmpty())
                    .flatMap(id -> {
                        try {
                            return agentTagRepository.findByTagId(Long.parseLong(id)).stream()
                                    .map(at -> at.getAgentId());
                        } catch (NumberFormatException e) {
                            return java.util.stream.Stream.empty();
                        }
                    })
                    .distinct()
                    .filter(agentId -> agentRepository.findById(agentId)
                            .map(a -> a.getStatus() == 1).orElse(false))
                    .collect(Collectors.toList());

            default -> List.of();
        };
    }
}
