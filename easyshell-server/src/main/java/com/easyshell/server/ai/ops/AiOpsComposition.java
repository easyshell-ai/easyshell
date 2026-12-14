package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.ops.repair.AiOpsRepairTools;
import com.easyshell.server.ai.tool.scope.OpsSessionToolProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Optional;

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
                .filter(incident -> context.userId().equals(incident.actorId())
                        && incident.agentId() != null && incident.generation() != null)
                .map(incident -> repairs.callbacks(context, incident.planId(), incident.incidentId(),
                        incident.agentId(), incident.generation()))
                .orElseGet(() -> new ToolCallback[0]);
    }
}
