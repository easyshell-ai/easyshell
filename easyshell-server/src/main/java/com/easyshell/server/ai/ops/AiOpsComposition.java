package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.ops.repair.AiOpsRepairTools;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.WorkspaceTargetResolver;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.OpsSessionToolProvider;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.ai.tool.scope.ScopedOperationCallbacks;
import com.easyshell.server.ai.tool.scope.ScopedReadToolFactory;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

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
        return new OpsSessionToolProvider() {
            @Override
            public ToolCallback[] operationsCallbacks(AiToolContext context) {
                return incident(context).map(i -> repairs.callbacks(context, i.planId(), i.incidentId(),
                        i.agentId(), i.generation())).orElseGet(() -> new ToolCallback[0]);
            }

            @Override
            public ToolCallback[] catalog(AiToolContext context) {
                return incident(context).map(i -> repairs.catalog(context, i.planId(), i.incidentId(),
                        i.agentId(), i.generation())).orElseGet(() -> new ToolCallback[0]);
            }

            private Optional<AiOpsIncidentContext.Context> incident(AiToolContext context) {
                return incidents.findBySession(context.sessionId())
                        .filter(i -> i.subscriptionId() == null && context.userId().equals(i.actorId())
                                && i.agentId() != null && i.generation() != null);
            }
        };
    }

    @Bean
    OpsSessionToolProvider.IncidentHost aiOpsChatOperationProvider(
            AiOpsIncidentContext incidents, AiChatSessionRepository sessions, WorkspaceTargetResolver targets,
            ScopedOperationCallbacks operations, ScopedReadToolFactory readTools) {
        return context -> {
            var incident = incidents.findBySession(context.sessionId())
                    .filter(value -> value.active() && value.subscriptionId() == null
                            && context.userId().equals(value.actorId()) && value.agentId() != null && value.generation() != null)
                    .orElse(null);
            if (incident == null) return Optional.empty();
            if (ResourceScopes.isBound(context.scope()) && ResourceScopes.selectedHosts(context.scope()).stream()
                    .noneMatch(host -> host.hostId().equals(incident.agentId()) && host.generation() == incident.generation())) {
                return Optional.empty();
            }
            var session = sessions.findById(context.sessionId()).orElse(null);
            if (session == null || !context.userId().equals(session.getUserId()) || session.getWorkspaceClusterId() != null
                    || session.getResourceAgentId() != null || session.getArchivedAt() != null) return Optional.empty();
            try {
                var capture = targets.capture(session, List.of(incident.agentId()), context.userId(), context.sourceIp());
                var bound = capture.context().withExecutionMode(context.executionMode()).withLinks(context.links());
                var selection = ResourceScopes.selection(bound);
                Runnable check = () -> {
                    if (!incidents.permitsChatOperation(selection, context.userId())) {
                        throw new BusinessException(403, "AI_OPS_SESSION_SCOPE_UNAVAILABLE");
                    }
                };
                check.run();
                return Optional.of(new OpsSessionToolProvider.HostCallbacks(
                        guarded(readTools.createBound(bound), check), guarded(operations.callbacks(bound), check)));
            } catch (BusinessException unavailable) {
                return Optional.empty();
            }
        };
    }

    private static ToolCallback[] guarded(ToolCallback[] callbacks, Runnable check) {
        return Arrays.stream(callbacks).map(callback -> new IncidentTool(callback, check)).toArray(ToolCallback[]::new);
    }

    private record IncidentTool(ToolCallback delegate, Runnable check) implements ToolCallback {
        @Override public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }
        @Override public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }
        @Override public String call(String input) { return invoke(() -> delegate.call(input)); }
        @Override public String call(String input, ToolContext context) { return invoke(() -> delegate.call(input, context)); }

        private String invoke(Supplier<String> callback) {
            try {
                check.run();
            } catch (BusinessException closed) {
                ServerToolInvocation.report(ToolOutcome.Status.REJECTED, "INCIDENT_HOST_SCOPE_UNAVAILABLE");
                throw closed;
            }
            // A later loss of scope cannot prove that the delegate did not dispatch.
            String result = callback.get();
            check.run();
            return result;
        }
    }
}
