package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.common.exception.BusinessException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Server-captured cross-cluster host proofs. Empty is a bound empty selection, never Global. */
public record HostSelection(List<ResourceScope> proofs) {
    public HostSelection {
        Objects.requireNonNull(proofs);
        var ids = new HashSet<String>();
        for (var proof : proofs) {
            if (proof == null || proof.resourceType() != ResourceType.HOST
                    || proof.hosts().size() != 1 || !proof.resourceId().equals(proof.hosts().get(0).hostId())
                    || proof.resourceGeneration() != proof.hosts().get(0).generation()
                    || !ids.add(proof.resourceId())) {
                throw new IllegalArgumentException("Exact unique host proofs required");
            }
        }
        proofs = proofs.stream().sorted(Comparator.comparing(ResourceScope::resourceId)).toList();
    }

    public List<ResourceScope.HostTarget> selectedHosts() {
        return proofs.stream().map(proof -> proof.hosts().get(0)).toList();
    }

    public HostSelection narrow(Collection<String> requestedIds) {
        if (requestedIds == null) return this;
        var ids = new HashSet<String>();
        for (String id : requestedIds) {
            if (id == null || id.isBlank() || !ids.add(id))
                throw new BusinessException(400, "Invalid or duplicate selected host");
        }
        var child = proofs.stream().filter(proof -> ids.contains(proof.resourceId())).toList();
        if (child.size() != ids.size()) throw new BusinessException(403, "Delegated selection cannot expand parent selection");
        return new HostSelection(child);
    }
}
