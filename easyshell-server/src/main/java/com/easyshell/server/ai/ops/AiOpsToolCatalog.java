package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.CapabilityRegistry.ScopeKind;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.OpsSessionToolProvider;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Collectors;

/** Resolves the persisted operations binding before selecting any host or extension callbacks. */
@Component
public record AiOpsToolCatalog(AiOpsIncidentContext incidents, AiOpsSessionTools nativeTools,
                               OpsSessionToolProvider.IncidentHost incidentHost,
                               ObjectProvider<OpsSessionToolProvider> providers) {

    /** Empty means a verified non-subscription. An invalid binding gets a closed registry. */
    public Optional<CapabilityRegistry> subscription(AiToolContext context) {
        var restricted = new CapabilityRegistry(context.executionMode(), ScopeKind.METRIC_SUBSCRIPTION);
        var links = context.links();
        if (links.reviewRef() != null) {
            if (context.executionMode() != ChatExecutionMode.PLAN) return Optional.of(restricted);
            var subscription = incidents.reviewSubscription(context);
            if (subscription == null) return Optional.empty();
            restricted.registerSource(Origin.OPERATIONS, subscription.toString(),
                    nativeTools.metricCallbacks(context, subscription));
            return Optional.of(restricted);
        }
        var binding = links.operations();
        var incident = incidents.findBySession(context.sessionId()).orElse(null);
        if (incident == null || binding == null || binding.incidentId() == null
                || !context.sessionId().equals(incident.sessionId()) || binding.incidentId() != incident.incidentId()
                || binding.planId() != incident.planId() || binding.actorId() != incident.actorId()
                || !context.userId().equals(incident.actorId())) return Optional.of(restricted);
        if (incident.subscriptionId() == null) return Optional.empty();
        restricted.registerSource(Origin.OPERATIONS, incident.subscriptionId().toString(), nativeTools.operationsCallbacks(context));
        return Optional.of(restricted);
    }

    public void register(CapabilityRegistry catalog, AiToolContext context) {
        if (catalog.reviewOnly()) {
            catalog.register(Origin.OPERATIONS, nativeTools.operationsCallbacks(context));
            return;
        }
        boolean configuration = context.links().configuration();
        if (catalog.interactive()) {
            var tools = nativeTools.catalog(context);
            String required = configuration ? "describeOpsPlan" : "readOpsIncident";
            if (Arrays.stream(tools).noneMatch(tool -> required.equals(tool.getToolDefinition().name()))) {
                throw new BusinessException(403, "AI_OPS_SESSION_SCOPE_UNAVAILABLE");
            }
            catalog.register(Origin.OPERATIONS, tools);
            if (configuration) return;
            providers.orderedStream().filter(provider -> provider != nativeTools)
                    .forEach(provider -> catalog.register(Origin.OPERATIONS, provider.catalog(context)));
        } else {
            providers.orderedStream().forEach(provider -> catalog.register(Origin.OPERATIONS, provider.operationsCallbacks(context)));
        }
        if (!configuration) incidentHost.resolve(context).ifPresent(host -> {
            catalog.register(Origin.SCOPED_READ, host.reads());
            catalog.register(Origin.SCOPED_OPERATIONS, host.operations());
        });
    }

    public String instructions(AiToolContext context) {
        if (context.links().configuration()) return nativeTools.operationsInstructions(context);
        String policy = "Start from the original monitoring evidence and relevant verified repair experience. "
                + "Use a shell only on the incident's bound host when needed. Use the repair workflow for "
                + "changes that require before/after verification or reuse authorization.";
        String guidance = providers.orderedStream().map(provider -> provider.operationsInstructions(context))
                .filter(text -> !text.isBlank()).collect(Collectors.joining("\n\n"));
        return guidance.isBlank() ? policy : policy + "\n\n" + guidance;
    }
}
