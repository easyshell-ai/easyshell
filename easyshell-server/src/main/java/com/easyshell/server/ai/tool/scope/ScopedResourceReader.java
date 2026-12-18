package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.tool.HostInventory;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.ClusterCustomFieldService.HostCustomFieldValue;
import com.easyshell.server.service.CurrentHostMetrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Shared typed reads. Every call revalidates its bound context before and after querying.
 * Views are deliberately unencoded: model-facing consumers must use the existing output filter.
 */
public final class ScopedResourceReader {

    private final ScopedToolAccess access;
    private final AgentRepository hosts;
    private final AgentTagRepository hostTags;
    private final ClusterRepository clusters;
    private final ClusterCustomFieldService customFields;

    public ScopedResourceReader(ScopedToolAccess access, AgentRepository hosts, AgentTagRepository hostTags,
                                ClusterRepository clusters) {
        this(access, hosts, hostTags, clusters, null);
    }

    public ScopedResourceReader(ScopedToolAccess access, AgentRepository hosts, AgentTagRepository hostTags,
                                ClusterRepository clusters,
                                ClusterCustomFieldService customFields) {
        this.access = Objects.requireNonNull(access);
        this.hosts = Objects.requireNonNull(hosts);
        this.hostTags = Objects.requireNonNull(hostTags);
        this.clusters = Objects.requireNonNull(clusters);
        this.customFields = customFields;
    }

    public List<HostView> listHosts(AiToolContext context) {
        return access.readBound(context, () -> loadHosts(context, null, true));
    }

    public List<HostView> listHostsByStatus(AiToolContext context, int status) {
        return access.readBound(context, () -> {
            if (status < 0 || status > 2) throw new BusinessException(400, "Invalid host status");
            return loadHosts(context, status, true);
        });
    }

    public HostTagsView getHostTags(AiToolContext context, String agentId) {
        return access.readBound(context, () -> {
            ResourceScopes.requireHost(context.scope(), agentId);
            loadHost(agentId);
            var names = HostInventory.labels(hostTags, List.of(agentId), true).getOrDefault(agentId, List.of());
            return new HostTagsView(agentId, names);
        });
    }

    public StatsView getDashboardStats(AiToolContext context) {
        return access.readBound(context, () -> {
            List<HostView> inventory = loadHosts(context, null, false);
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

    private List<HostView> loadHosts(AiToolContext context, Integer status, boolean includeFields) {
        var selected = ResourceScopes.selectedHosts(context.scope());
        var result = new ArrayList<HostView>(selected.size());
        var now = StorageTime.now();
        for (int start = 0; start < selected.size(); start += HostInventory.BATCH_SIZE) {
            var batch = selected.subList(start, Math.min(start + HostInventory.BATCH_SIZE, selected.size()));
            var ids = batch.stream().map(ResourceScope.HostTarget::hostId).toList();
            var byId = HostInventory.exactBatch(hosts, ids);
            if (status != null) {
                batch = batch.stream().filter(target -> status.equals(byId.get(target.hostId()).getStatus())).toList();
                if (batch.isEmpty()) continue;
                ids = batch.stream().map(ResourceScope.HostTarget::hostId).toList();
            }
            Map<String, List<HostCustomFieldValue>> fields = includeFields && customFields != null
                    ? customFields.forAgents(ids) : Map.of();
            for (var target : batch) {
                Agent host = byId.get(target.hostId());
                var usage = CurrentHostMetrics.current(host, target.generation(), now);
                result.add(new HostView(target.hostId(), target.generation(), host.getHostname(), host.getIp(),
                        host.getOs(), host.getArch(), host.getStatus(), usage.cpu(), usage.memory(), usage.disk(),
                        customFieldViews(fields.getOrDefault(target.hostId(), List.of()))));
            }
        }
        return List.copyOf(result);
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
        var fields = customFields == null ? java.util.List.<com.easyshell.server.model.vo.ClusterCustomFieldVO>of()
                : customFields.listFields(id);
        var values = customFields == null ? java.util.Map.<String, java.util.Map<String, Object>>of()
                : customFields.valuesByAgent(id);
        return new ClusterView(cluster.getId(), cluster.getName(), cluster.getDescription(), selected.size(),
                selected.stream().map(host -> new MemberView(host.hostId(), host.generation(),
                        values.getOrDefault(host.hostId(), java.util.Map.of()))).toList(), fields);
    }

    private long count(List<HostView> inventory, int status) {
        return inventory.stream().filter(host -> Integer.valueOf(status).equals(host.status())).count();
    }

    private Double average(List<Double> values) {
        var average = values.stream().filter(Objects::nonNull).mapToDouble(Double::doubleValue).average();
        return average.isPresent() ? average.getAsDouble() : null;
    }

    private List<HostCustomFieldView> customFieldViews(List<HostCustomFieldValue> values) {
        if (values.isEmpty()) return List.of();
        return values.stream()
                .map(value -> new HostCustomFieldView(value.clusterId(), value.clusterName(), value.fieldId(),
                        value.label(), value.type(), value.value()))
                .toList();
    }

    public record HostView(String id, long generation, String hostname, String ip, String os, String arch,
                           Integer status, Double cpuUsage, Double memUsage, Double diskUsage,
                           List<HostCustomFieldView> customFields) { }
    public record HostCustomFieldView(long clusterId, String clusterName, long fieldId, String label,
                                      String type, Object value) { }
    public record HostTagsView(String hostId, List<String> tags) { }
    public record StatsView(int total, long online, long offline, long unstable,
                            Double averageCpu, Double averageMemory, Double averageDisk) { }
    public record MemberView(String hostId, long generation, java.util.Map<String, Object> customFields) {
        public MemberView(String hostId, long generation) { this(hostId, generation, java.util.Map.of()); }
    }
    public record ClusterView(Long id, String name, String description, int hostCount, List<MemberView> hosts,
                              List<com.easyshell.server.model.vo.ClusterCustomFieldVO> customFields) {
        public ClusterView(Long id, String name, String description, int hostCount, List<MemberView> hosts) {
            this(id, name, description, hostCount, hosts, java.util.List.of());
        }
    }
}
