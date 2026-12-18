package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/** Registered by BoundResourceChatConfiguration; no global-tool fallback or migration. */
public final class ScopedReadToolFactory {
    private static final Set<String> HOST_TOOLS = Set.of("listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats");
    private static final Set<String> CLUSTER_TOOLS = Set.of("listClusters", "getClusterDetail");
    private final ScopedToolAccess access;
    private final ScopedResourceReader reader;
    private final AgentRepository hosts;
    private final AgentTagRepository hostTags;
    private final TagRepository tags;
    private final ClusterRepository clusters;
    private final ClusterCustomFieldService customFields;
    private final ScopedToolOutput output;

    public ScopedReadToolFactory(ScopedToolAccess access, AgentRepository hosts, AgentTagRepository hostTags,
                                 TagRepository tags, ClusterRepository clusters,
                                 ObjectMapper mapper, SensitiveDataFilter filter) {
        this(access, hosts, hostTags, tags, clusters, mapper, filter, null);
    }

    public ScopedReadToolFactory(ScopedToolAccess access, AgentRepository hosts, AgentTagRepository hostTags,
                                 TagRepository tags, ClusterRepository clusters,
                                 ObjectMapper mapper, SensitiveDataFilter filter,
                                 ClusterCustomFieldService customFields) {
        this.access = Objects.requireNonNull(access);
        this.reader = new ScopedResourceReader(access, hosts, hostTags, tags, clusters, customFields);
        this.hosts = hosts;
        this.hostTags = hostTags;
        this.tags = tags;
        this.clusters = clusters;
        this.customFields = customFields;
        this.output = new ScopedToolOutput(mapper, filter);
    }

    /** Uses the caller's resource transaction; never falls back to the chat revalidator. */
    public ScopedResourceReader transactionalReader(LiteUserAccess users, ResourceAgentService resources) {
        Objects.requireNonNull(resources);
        var transactionalAccess = new ScopedToolAccess(users, resources::requireExactReadScopesInCurrentTransaction);
        return new ScopedResourceReader(transactionalAccess, hosts, hostTags, tags, clusters, customFields);
    }

    public ToolCallback[] createBound(AiToolContext context) {
        access.requireBoundReadable(context);
        // Even direct factory callers cannot turn an empty selection into any tool capability.
        if (ResourceScopes.selectedHosts(context.scope()).isEmpty()) return new ToolCallback[0];
        var hostTool = new ScopedHostReadTool(context, reader, output);
        boolean cluster = !(context.scope() instanceof AiToolContext.Hosts)
                && ResourceScopes.parentProof(context.scope()).resourceType() == ResourceType.CLUSTER;
        ToolCallback[] callbacks = cluster
                ? ToolCallbacks.from(hostTool, new ScopedClusterReadTool(context, reader, output))
                : ToolCallbacks.from(hostTool);
        Set<String> expected = new HashSet<>(HOST_TOOLS);
        if (cluster) expected.addAll(CLUSTER_TOOLS);
        Set<String> actual = new HashSet<>();
        Arrays.stream(callbacks).forEach(callback -> actual.add(callback.getToolDefinition().name()));
        if (callbacks.length != expected.size() || !actual.equals(expected)) {
            throw new IllegalStateException("Unreviewed scoped tool registration");
        }
        return callbacks;
    }
}
