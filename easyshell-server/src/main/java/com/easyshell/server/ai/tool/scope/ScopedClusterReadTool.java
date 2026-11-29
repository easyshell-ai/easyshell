package com.easyshell.server.ai.tool.scope;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public final class ScopedClusterReadTool {
    private final AiToolContext context;
    private final ScopedResourceReader reader;
    private final ScopedToolOutput output;

    ScopedClusterReadTool(AiToolContext context, ScopedResourceReader reader, ScopedToolOutput output) {
        this.context = context;
        this.reader = reader;
        this.output = output;
    }

    @Tool(description = "List only the bound cluster, with its scoped member count.")
    public String listClusters() {
        return output.encode(reader.listClusters(context));
    }

    @Tool(description = "Read only the bound cluster, its custom field definitions, and exact scoped host identities and values. Other clusters are rejected.")
    public String getClusterDetail(@ToolParam(description = "Exact bound cluster ID") Long id) {
        return output.encode(reader.getClusterDetail(context, id));
    }
}
