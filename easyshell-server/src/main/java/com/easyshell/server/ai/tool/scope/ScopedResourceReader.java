package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.TagRepository;

import java.util.List;
import java.util.Objects;

/** Shared typed reads. Every call revalidates its bound context before and after querying.
 * Views are deliberately unencoded: model-facing consumers must use the existing output filter.
 */
public final class ScopedResourceReader {
    private final ScopedToolAccess access;
    private final AgentRepository hosts;
    private final AgentTagRepository hostTags;
    private final TagRepository tags;
    private final ClusterRepository clusters;

    public ScopedResourceReader(ScopedToolAccess access, AgentRepository hosts, AgentTagRepository hostTags,
                                TagRepository tags, ClusterRepository clusters) {
        this.access = Objects.requireNonNull(access);
        this.hosts = Objects.requireNonNull(hosts);
        this.hostTags = Objects.requireNonNull(hostTags);
        this.tags = Objects.requireNonNull(tags);
        this.clusters = Objects.requireNonNull(clusters);
    }

    public List<HostView> listHosts(AiToolContext context) {
        return access.readBound(context, () -> loadHosts(context));
    }

    public List<HostView> listHostsByStatus(AiToolContext context, int status) {
        return access.readBound(context, () -> {
            if (status < 0 || status > 2) throw new BusinessException(400, "Invalid host status");
            return loadHosts(context).stream().filter(host -> Integer.valueOf(status).equals(host.status())).toList();
        });
    }

    public HostTagsView getHostTags(AiToolContext context, String agentId) {
        return access.readBound(context, () -> {
            ResourceScopes.requireHost(context.scope(), agentId);
            loadHost(agentId);
            List<String> names = hostTags.findByAgentId(agentId).stream().map(relation -> {
                if (!agentId.equals(relation.getAgentId()) || relation.getTagId() == null) {
                    throw new BusinessException(409, "Invalid host tag relation");
                }
                return tags.findById(relation.getTagId())
                        .orElseThrow(() -> new BusinessException(409, "Host tag unavailable")).getName();
            }).toList();
            return new HostTagsView(agentId, names);
        });
    }

    public StatsView getDashboardStats(AiToolContext context) {
        return access.readBound(context, () -> {
            List<HostView> inventory = loadHosts(context);
            return new StatsView(inventory.size(), count(inventory, 1), count(inventory, 0),
                    count(inventory, 2), average(inventory.stream().map(HostView::cpuUsage).toList()),
                    average(inventory.stream().map(HostView::memUsage).toList()),
                    average(inventory.stream().map(HostView::diskUsage).toList()));
        });
    }

    public List<ClusterView> listClusters(AiToolContext context) {
        return access.read(context, scope -> List.of(loadCluster(context, scope, Long.valueOf(scope.resourceId()))));
    }

    public ClusterView getClusterDetail(AiToolContext context, Long id) {
        return access.read(context, scope -> loadCluster(context, scope, id));
    }

    private List<HostView> loadHosts(AiToolContext context) {
        // Exact lookups preserve completeness; an empty scope performs no host query.
        return ResourceScopes.selectedHosts(context.scope()).stream().map(target -> {
            Agent host = loadHost(target.hostId());
            return new HostView(host.getId(), target.generation(), host.getHostname(), host.getIp(),
                    host.getOs(), host.getArch(), host.getStatus(), finite(host.getCpuUsage()),
                    finite(host.getMemUsage()), finite(host.getDiskUsage()));
        }).toList();
    }

    private Agent loadHost(String id) {
        Agent host = hosts.findById(id).orElseThrow(() -> new BusinessException(409, "Scoped host unavailable"));
        if (!id.equals(host.getId())) throw new BusinessException(409, "Scoped host identity mismatch");
        return host;
    }

    private ClusterView loadCluster(AiToolContext context, ResourceScope scope, Long id) {
        access.requireCluster(scope, id);
        var cluster = clusters.findById(id).orElseThrow(() -> new BusinessException(409, "Scoped cluster unavailable"));
        if (!id.equals(cluster.getId())) throw new BusinessException(409, "Scoped cluster identity mismatch");
        var selected = ResourceScopes.selectedHosts(context.scope());
        return new ClusterView(cluster.getId(), cluster.getName(), cluster.getDescription(), selected.size(),
                selected.stream().map(host -> new MemberView(host.hostId(), host.generation())).toList());
    }

    private long count(List<HostView> inventory, int status) {
        return inventory.stream().filter(host -> Integer.valueOf(status).equals(host.status())).count();
    }

    private Double finite(Double value) {
        return value != null && Double.isFinite(value) ? value : null;
    }

    private Double average(List<Double> values) {
        var average = values.stream().filter(Objects::nonNull).mapToDouble(Double::doubleValue).average();
        return average.isPresent() ? average.getAsDouble() : null;
    }

    public record HostView(String id, long generation, String hostname, String ip, String os, String arch,
                           Integer status, Double cpuUsage, Double memUsage, Double diskUsage) { }
    public record HostTagsView(String hostId, List<String> tags) { }
    public record StatsView(int total, long online, long offline, long unstable,
                            Double averageCpu, Double averageMemory, Double averageDisk) { }
    public record MemberView(String hostId, long generation) { }
    public record ClusterView(Long id, String name, String description, int hostCount, List<MemberView> hosts) { }
}
