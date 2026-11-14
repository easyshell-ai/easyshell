package com.easyshell.server.ai.resource;

import java.util.List;

/** Read-only snapshot, not dispatch authority or an execution revision. Empty means no hosts. */
public record ResourceScope(String resourceAgentId, ResourceType resourceType, String resourceId,
                            long resourceGeneration, Long userId, String sourceIp, List<HostTarget> hosts,
                            long membershipRevision) {
    /** Legacy host-only constructor. A cluster scope must explicitly freeze its revision. */
    public ResourceScope(String resourceAgentId, ResourceType resourceType, String resourceId,
                         long resourceGeneration, Long userId, String sourceIp, List<HostTarget> hosts) {
        this(resourceAgentId, resourceType, resourceId, resourceGeneration, userId, sourceIp, hosts, 0);
    }
    public ResourceScope {
        if (resourceAgentId == null || resourceAgentId.isBlank() || resourceType == null
                || resourceId == null || resourceId.isBlank() || userId == null || userId <= 0
                || (resourceType == ResourceType.HOST ? resourceGeneration <= 0 || membershipRevision != 0
                    : resourceGeneration != 0 || membershipRevision <= 0)) {
            throw new IllegalArgumentException("Incomplete scope identity");
        }
        hosts = hosts.stream().distinct().sorted(java.util.Comparator.comparing(HostTarget::hostId)
                .thenComparingLong(HostTarget::generation)).toList();
        if (hosts.stream().map(HostTarget::hostId).distinct().count() != hosts.size()) {
            throw new IllegalArgumentException("Conflicting host generations");
        }
    }

    public record HostTarget(String hostId, long generation) {
        public HostTarget {
            if (hostId == null || hostId.isBlank() || generation <= 0) {
                throw new IllegalArgumentException("Invalid host identity");
            }
        }
    }
}
