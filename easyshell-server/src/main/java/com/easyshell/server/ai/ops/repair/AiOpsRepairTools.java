package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Binding;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class AiOpsRepairTools {
    private final AiOpsRepairService repairs;
    private final AiOpsRepairLibrary library;
    private final AiOpsRepairStore store;

    public ToolCallback[] callbacks(AiToolContext context, long planId, long incidentId, String agentId, long generation) {
        if (context.executionMode() != ChatExecutionMode.BUILD || planId <= 0 || incidentId <= 0
                || agentId == null || agentId.isBlank() || generation <= 0) return new ToolCallback[0];
        if (ResourceScopes.isBound(context.scope()) && ResourceScopes.selectedHosts(context.scope()).stream()
                .noneMatch(host -> agentId.equals(host.hostId()) && generation == host.generation())) return new ToolCallback[0];
        var binding = new Binding(context.userId(), context.sessionId(), planId, incidentId, agentId, generation);
        try {
            repairs.requireScope(binding, false);
        } catch (BusinessException unavailable) {
            return new ToolCallback[0];
        }
        var callbacks = ToolCallbacks.from(new Bound(context, binding));
        try {
            repairs.requireScope(binding, true);
            return callbacks;
        } catch (BusinessException closed) {
            var dispatchTools = Set.of("proposeOpsRepair", "reuseOpsRepair");
            return Arrays.stream(callbacks).filter(tool -> !dispatchTools.contains(tool.getToolDefinition().name()))
                    .toArray(ToolCallback[]::new);
        }
    }

    public final class Bound {
        private final AiToolContext context;
        private final Binding binding;

        private Bound(AiToolContext context, Binding binding) {
            this.context = context;
            this.binding = binding;
        }

        @Tool(description = """
                Propose exactly one repair on the incident host, subject to confirmation or plan auto-approval.
                Before and after predicates must each include the triggering probe ID and metric and use
                trusted plan monitor data. Additional cause predicates narrow reuse. Every metric is
                measured by the platform; do not supply observations. Use scriptContent, an existing scriptId,
                or scriptVersionId from an experience to copy the exact version without inheriting approval.
                """)
        public String proposeOpsRepair(String title, String cause,
                @ToolParam(required = false) String scriptContent, @ToolParam(required = false) Long scriptId,
                @ToolParam(required = false) Long scriptVersionId,
                @ToolParam(required = false) Map<String, String> parameters,
                @ToolParam(required = false) Integer timeoutSeconds,
                List<AiOpsRepairEvidence.Condition> before, List<AiOpsRepairEvidence.Condition> after) {
            return store.json(repairs.propose(context, binding, invocation("proposeOpsRepair"),
                    new AiOpsRepairService.Proposal(title, cause, scriptContent, scriptId, scriptVersionId,
                            parameters, timeoutSeconds, before, after)));
        }

        @Tool(description = "Reuse a verified version only through a live authorization ID for this host and exact monitor predicates. Never retry an unknown result.")
        public String reuseOpsRepair(long authorizationId) {
            return store.json(repairs.reuse(context, binding, invocation("reuseOpsRepair"), authorizationId));
        }

        @Tool(description = "Read the repair status, durable receipt and independent verification evidence for the current incident.")
        public String getOpsRepairStatus() {
            invocation("getOpsRepairStatus");
            repairs.requireScope(binding, false);
            return store.json(library.details(binding.actorId(), binding.incidentId()));
        }

        @Tool(description = """
                List verified local experience, then relevant cluster and general references, along with
                this host's authorization IDs. References may be used to propose another repair;
                they do not transfer any authorization.
                """)
        public String listOpsRepairExperience() {
            invocation("listOpsRepairExperience");
            return store.json(library.references(binding));
        }

        @Tool(description = "Summarize this host's already verified experience as a CLUSTER or GENERAL reference. It grants no execution authorization.")
        public String shareOpsRepairExperience(long experienceId, AiOpsRepairLibrary.ScopeKind scope,
                @ToolParam(required = false) Long clusterId, String title, String summary) {
            invocation("shareOpsRepairExperience");
            return store.json(Map.of("id", library.share(binding, experienceId, scope, clusterId, title, summary)));
        }

        private String invocation(String name) {
            var call = ServerToolInvocation.current();
            if (call == null || !Objects.equals(call.context(), context) || !name.equals(call.toolName())) {
                throw new BusinessException(403, "Trusted AI Ops tool invocation required");
            }
            return call.id();
        }
    }
}
