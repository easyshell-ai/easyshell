package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.ops.repair.AiOpsRepairTools;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.WorkspaceTargetResolver;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.OpsSessionToolProvider;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.ai.tool.scope.ScopedOperationCallbacks;
import com.easyshell.server.ai.tool.scope.ScopedReadToolFactory;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Optional;
import java.util.List;

@Configuration(proxyBeanMethods = false)
class AiOpsComposition {
    @Bean
    AiOpsRepairScope aiOpsRepairScope(AiOpsIncidentContext incidents) {
        return new AiOpsRepairScope() {
            @Override
            public Optional<Scope> resolve(Binding binding, boolean requireFiring) {
                return incidents.resolveRepairScope(binding, requireFiring);
            }

            @Override
            public Optional<Scope> resolveAtSend(Binding binding) {
                return incidents.resolveRepairScopeAtSend(binding);
            }
        };
    }

    @Bean
    OpsSessionToolProvider aiOpsRepairToolProvider(AiOpsIncidentContext incidents, AiOpsRepairTools repairs) {
        return context -> incidents.findBySession(context.sessionId())
                .filter(incident -> incident.subscriptionId() == null && context.userId().equals(incident.actorId())
                        && incident.agentId() != null && incident.generation() != null)
                .map(incident -> repairs.callbacks(context, incident.planId(), incident.incidentId(),
                        incident.agentId(), incident.generation()))
                .orElseGet(() -> new ToolCallback[0]);
    }

    @Bean
    OpsSessionToolProvider aiOpsChatOperationProvider(AiOpsIncidentContext incidents, AiChatSessionRepository sessions,
                                                      WorkspaceTargetResolver targets, ScopedOperationCallbacks operations,
                                                      ScopedReadToolFactory readTools) {
        return context -> {
            var incident = incidents.findBySession(context.sessionId())
                    .filter(value -> value.active() && value.subscriptionId() == null
                            && context.userId().equals(value.actorId()) && value.agentId() != null)
                    .orElse(null);
            if (incident == null) return new ToolCallback[0];
            if (ResourceScopes.isBound(context.scope()) && ResourceScopes.selectedHosts(context.scope()).stream()
                    .noneMatch(host -> host.hostId().equals(incident.agentId()) && host.generation() == incident.generation())) {
                return new ToolCallback[0];
            }
            var session = sessions.findById(context.sessionId()).orElse(null);
            if (session == null) return new ToolCallback[0];
            try {
                var capture = targets.capture(session, List.of(incident.agentId()), context.userId(), context.sourceIp());
                var bound = capture.context().withExecutionMode(context.executionMode());
                if (!incidents.permitsChatOperation(context.sessionId(), context.userId(), ResourceScopes.parentProofs(bound.scope()))) {
                    return new ToolCallback[0];
                }
                return java.util.stream.Stream.concat(java.util.Arrays.stream(readTools.createBound(bound)),
                        java.util.Arrays.stream(operations.callbacks(bound))).toArray(ToolCallback[]::new);
            } catch (BusinessException unavailable) {
                return new ToolCallback[0];
            }
        };
    }
}
