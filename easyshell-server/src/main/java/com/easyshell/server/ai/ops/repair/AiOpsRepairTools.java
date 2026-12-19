package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Binding;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.tool.TaskDetailWait;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.support.ToolDefinitions;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
public class AiOpsRepairTools {
    private final AiOpsRepairService repairs;
    private final AiOpsRepairLibrary library;
    private final ObjectWriter output;

    public AiOpsRepairTools(AiOpsRepairService repairs, AiOpsRepairLibrary library, ObjectMapper json) {
        this.repairs = repairs;
        this.library = library;
        // Match HTTP timestamps without changing stored evidence or the bytes used for digests.
        var time = new SimpleModule("repair-tool-time");
        time.addSerializer(LocalDateTime.class, new JsonSerializer<>() {
            @Override public void serialize(LocalDateTime value, JsonGenerator out, SerializerProvider provider) throws IOException {
                out.writeString(StorageTime.iso(value));
            }
        });
        this.output = json.copy().registerModule(time).writer();
    }

    private String toolJson(Object value) {
        try {
            return output.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot encode repair tool response", error);
        }
    }

    public ToolCallback[] callbacks(AiToolContext context, long planId, long incidentId, String agentId, long generation) {
        if (context.executionMode() != ChatExecutionMode.BUILD) return new ToolCallback[0];
        return catalog(context, planId, incidentId, agentId, generation);
    }

    public ToolCallback[] catalog(AiToolContext context, long planId, long incidentId, String agentId, long generation) {
        if (planId <= 0 || incidentId <= 0
                || agentId == null || agentId.isBlank() || generation <= 0) return new ToolCallback[0];
        if (ResourceScopes.isBound(context.scope()) && ResourceScopes.selectedHosts(context.scope()).stream()
                .noneMatch(host -> agentId.equals(host.hostId()) && generation == host.generation())) return new ToolCallback[0];
        var binding = new Binding(context.userId(), context.sessionId(), planId, incidentId, agentId, generation);
        try {
            repairs.requireCatalogScope(context, binding, false);
        } catch (BusinessException unavailable) {
            return new ToolCallback[0];
        }
        ToolCallback[] callbacks = switch (context.executionMode()) {
            case BUILD -> ToolCallbacks.from(new Bound(context, binding));
            case PLAN -> Arrays.stream(Bound.class.getDeclaredMethods())
                    .filter(method -> method.isAnnotationPresent(Tool.class))
                    .map(ToolDefinitions::from).map(CapabilityRegistry.RequiresBuild::new)
                    .toArray(ToolCallback[]::new);
        };
        try {
            repairs.requireCatalogScope(context, binding, true);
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
                After dispatch check getOpsRepairStatus, not getTaskDetail, for the receipt and retest.
                """)
        public String proposeOpsRepair(String title, String cause,
                @ToolParam(required = false) String scriptContent, @ToolParam(required = false) Long scriptId,
                @ToolParam(required = false) Long scriptVersionId,
                @ToolParam(required = false) Map<String, String> parameters,
                @ToolParam(required = false) Integer timeoutSeconds,
                List<AiOpsRepairEvidence.Condition> before, List<AiOpsRepairEvidence.Condition> after) {
            return toolJson(repairs.propose(context, binding, invocation("proposeOpsRepair"),
                    new AiOpsRepairService.Proposal(title, cause, scriptContent, scriptId, scriptVersionId,
                            parameters, timeoutSeconds, before, after)));
        }

        @Tool(description = """
                Reuse an original verified HOST experience from listOpsRepairExperience by its id.
                The server checks the current user's permission and exact monitor predicates.
                Verified experience alone is not permission. REPAIR_REUSE_NOT_GRANTED means this call
                did not dispatch. If repair is warranted, proposeOpsRepair can request confirmation.
                Cluster and general references are proposal-only. Never retry an unknown result.
                After dispatch use getOpsRepairStatus for the receipt and independent retest.
                """)
        public String reuseOpsRepair(long experienceId) {
            return toolJson(repairs.reuseExperience(context, binding, invocation("reuseOpsRepair"), experienceId));
        }

        @Tool(description = "Read the repair status, durable receipt and independent retest. Waits up to 15 seconds for an in-flight repair. Only VERIFIED establishes successful repair.")
        public String getOpsRepairStatus() {
            invocation("getOpsRepairStatus");
            var status = library.toolStatus(context, binding);
            var current = status.verification();
            var run = OrchestrationRun.current();
            if (current != null && current.inFlight() && run != null) {
                // Wait outside the read transaction; reauthorize before returning fresh evidence.
                TaskDetailWait.await(() -> library.awaitingVerification(binding, current.attemptId()), 15_000, run);
                status = library.toolStatus(context, binding);
            }
            return toolJson(status);
        }

        @Tool(description = """
                List local verified proposals before derived runs, then cluster and general references.
                References may be used to propose another repair; they do not transfer any authorization.
                """)
        public String listOpsRepairExperience() {
            invocation("listOpsRepairExperience");
            return toolJson(library.references(context, binding));
        }

        @Tool(description = "Summarize this host's already verified experience as a CLUSTER or GENERAL reference. It grants no execution authorization.")
        public String shareOpsRepairExperience(long experienceId, AiOpsRepairLibrary.ScopeKind scope,
                @ToolParam(required = false) Long clusterId, String title, String summary) {
            invocation("shareOpsRepairExperience");
            return toolJson(Map.of("id", library.share(context, binding, experienceId, scope, clusterId, title, summary)));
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
