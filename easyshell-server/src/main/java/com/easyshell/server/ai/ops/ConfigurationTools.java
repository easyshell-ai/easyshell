package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.RestrictedCore;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.service.ChatSessionLinks;

import java.util.List;

/** A pending start has a selection but no executable operations scope. */
final class ConfigurationTools {
    private ConfigurationTools() {}

    static List<CapabilityRegistry.Identity> initial(AiOpsStore.PlanRow plan, OpsStartOrigin origin,
                                                     boolean hosts, boolean probes) {
        var catalog = new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.OPERATIONS, true);
        RestrictedCore.describePending(catalog);
        boolean network = !plan.networkTargets().isEmpty();
        catalog.describeMissing(Origin.OPERATIONS, AiOpsSessionTools.ConfigRead.class, "describeOpsPlan");
        if (hosts || network) catalog.describeMissing(Origin.OPERATIONS, AiOpsSessionTools.SourceRead.class, "findOpsMonitorSources");
        if (hosts) catalog.describeMissing(Origin.OPERATIONS, AiOpsSessionTools.RuleRead.class, "listOpsRules");
        if (network) catalog.describeMissing(Origin.OPERATIONS, AiOpsSessionTools.NativeRead.class, "listOpsNetworkMonitors");
        if (probes) catalog.describeMissing(Origin.OPERATIONS, AiOpsSessionTools.ConfigRead.class, "readOpsNetworkProbe");
        var reservation = new ChatSessionLinks.Operations(plan.id(), plan.version(), plan.actorId(), null, null, origin);
        catalog.selectInitialTools(new ChatSessionLinks(reservation, null, false));
        return TurnToolContext.initialSelection(catalog);
    }
}
