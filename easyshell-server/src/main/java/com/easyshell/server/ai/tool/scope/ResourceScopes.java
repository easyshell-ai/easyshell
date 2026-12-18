package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import java.util.List;

/** Proof extraction is for revalidation ONLY. Queries and dispatch targets use selectedHosts. */
public final class ResourceScopes {
    private ResourceScopes() { }

    public static boolean isBound(AiToolContext.Scope scope) {
        return scope instanceof AiToolContext.Resource || scope instanceof AiToolContext.Selected
                || scope instanceof AiToolContext.Hosts;
    }

    public static ResourceScope parentProof(AiToolContext.Scope scope) {
        if (scope instanceof AiToolContext.Resource resource) return resource.value();
        if (scope instanceof AiToolContext.Selected selected) return selected.value().parentProof();
        throw new BusinessException(403, "Resource scope required");
    }

    public static List<ResourceScope.HostTarget> selectedHosts(AiToolContext.Scope scope) {
        if (scope instanceof AiToolContext.Hosts hosts) return hosts.value().selectedHosts();
        if (scope instanceof AiToolContext.Selected selected) return selected.value().selectedHosts();
        return parentProof(scope).hosts();
    }

    public static List<ResourceScope> parentProofs(AiToolContext.Scope scope) {
        if (scope instanceof AiToolContext.Hosts hosts) return hosts.value().proofs();
        return List.of(parentProof(scope));
    }

    public static DispatchSource.Selection selection(AiToolContext context) {
        if (!(context.scope() instanceof AiToolContext.Hosts hosts)) {
            throw new BusinessException(403, "Host selection required");
        }
        return new DispatchSource.Selection(DispatchSource.chatSession(context.sessionId(), context.sourceIp()),
                hosts.value().proofs(), incident(context));
    }

    public static DispatchProvenance.Incident incident(AiToolContext context) {
        var start = context.links().operations();
        if (start == null) return null;
        if (start.incidentId() == null || start.planVersion() == null || start.firstRunId() == null
                || start.actorId() != context.userId() || start.origin() == null
                || !start.origin().validFor(start.actorId(), start.incidentId())) {
            throw new BusinessException(403, "Incident source unavailable");
        }
        return new DispatchProvenance.Incident(start.planId(), start.planVersion(), start.incidentId(), start.firstRunId());
    }

    public static void requireHost(AiToolContext.Scope scope, String hostId) {
        if (selectedHosts(scope).stream().noneMatch(host -> host.hostId().equals(hostId))) {
            throw new BusinessException(403, "Host outside selected scope");
        }
    }
}
