package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceScope.HostTarget;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.common.exception.BusinessException;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Server-created intersection constraint. The full proof is never replaced by a trimmed scope.
 * Queries/aggregates/outputs must use selectedHosts, while revalidation uses parentProof.
 * This value is neither an ACL nor dispatch authority; never deserialize it from HTTP/model data. */
public record ResourceSelection(ResourceScope parentProof, List<HostTarget> selectedHosts) {
    public ResourceSelection {
        Objects.requireNonNull(parentProof, "Full parent proof required");
        Objects.requireNonNull(selectedHosts, "Explicit selection required");
        if (parentProof.resourceType() != ResourceType.CLUSTER) {
            throw new IllegalArgumentException("Cluster parent proof required");
        }
        var ids = new HashSet<String>();
        for (HostTarget host : selectedHosts) {
            if (host == null || !ids.add(host.hostId()) || !parentProof.hosts().contains(host)) {
                throw new BusinessException(400, "Selected host is outside parent proof or duplicated");
            }
        }
        selectedHosts = selectedHosts.stream().sorted(java.util.Comparator.comparing(HostTarget::hostId)).toList();
    }

    /** Null means all frozen members. Explicit empty means no hosts, never global. */
    public static ResourceSelection select(ResourceScope parentProof, Collection<String> requestedIds) {
        if (requestedIds == null) return new ResourceSelection(parentProof, parentProof.hosts());
        var ids = new HashSet<String>();
        for (String id : requestedIds) {
            if (id == null || id.isBlank() || !ids.add(id)) {
                throw new BusinessException(400, "Invalid or duplicate selected host");
            }
        }
        var selected = parentProof.hosts().stream().filter(host -> ids.contains(host.hostId())).toList();
        if (selected.size() != ids.size()) {
            throw new BusinessException(400, "Selected host is outside workspace");
        }
        return new ResourceSelection(parentProof, selected);
    }

    /** Delegation may retain or narrow this selection; it cannot return to all parent members. */
    public ResourceSelection narrow(Collection<String> requestedIds) {
        if (requestedIds == null) return this;
        var child = select(parentProof, requestedIds);
        if (!selectedHosts.containsAll(child.selectedHosts())) {
            throw new BusinessException(403, "Delegated selection cannot expand parent selection");
        }
        return child;
    }

    public void requireHost(String hostId) {
        if (selectedHosts.stream().noneMatch(host -> host.hostId().equals(hostId))) {
            throw new BusinessException(403, "Host outside selected scope");
        }
    }

    /** Fail closed for ANY parent membership/revision/generation/actor change. */
    public void requireExactParent(ResourceScope current) {
        if (!parentProof.equals(current)) throw new BusinessException(409, "Selection parent scope changed");
    }
}
