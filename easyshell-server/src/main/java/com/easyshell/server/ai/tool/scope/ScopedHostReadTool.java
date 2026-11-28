package com.easyshell.server.ai.tool.scope;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/** Deliberately not a bean: each instance is bound to one immutable server context. */
public final class ScopedHostReadTool {
    private final AiToolContext context;
    private final ScopedResourceReader reader;
    private final ScopedToolOutput output;

    ScopedHostReadTool(AiToolContext context, ScopedResourceReader reader, ScopedToolOutput output) {
        this.context = context;
        this.reader = reader;
        this.output = output;
    }

    @Tool(description = "List current host inventory only inside the bound resource scope, including cluster custom field values.")
    public String listHosts() {
        return output.encode(reader.listHosts(context));
    }

    @Tool(description = "List hosts inside the bound resource scope by status: 0 offline, 1 online, 2 unstable.")
    public String listHostsByStatus(@ToolParam(description = "Host status: 0, 1 or 2") int status) {
        return output.encode(reader.listHostsByStatus(context, status));
    }

    @Tool(description = "Read tags for a host inside the bound resource scope. Other targets are rejected.")
    public String getHostTags(@ToolParam(description = "Exact host ID from the bound inventory") String agentId) {
        return output.encode(reader.getHostTags(context, agentId));
    }

    @Tool(description = "Get host counts and average current utilization only for the bound resource scope.")
    public String getDashboardStats() {
        return output.encode(reader.getDashboardStats(context));
    }
}
