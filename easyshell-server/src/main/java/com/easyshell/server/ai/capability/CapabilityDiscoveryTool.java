package com.easyshell.server.ai.capability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** Local catalog search. No target arguments, remote enumeration or generic invocation surface. */
final class CapabilityDiscoveryTool implements ToolCallback {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name("findCapabilities")
            .description("Find eligible tools by goal: AI Operations (AI 运维) for ongoing monitoring plans and alerts, "
                    + "Host Security (主机安全) for new security investigations, or hosts, clusters, tasks, workflows, "
                    + "knowledge and selected extensions. No action is performed. "
                    + "Wait for the next model request and use only tools actually provided there.")
            .inputSchema("""
                    {"type":"object","properties":{"query":{"type":"string","minLength":1,"maxLength":160}},
                     "required":["query"],"additionalProperties":false}
                    """).build();
    private final TurnToolContext turn;

    CapabilityDiscoveryTool(TurnToolContext turn) { this.turn = turn; }

    @Override public ToolDefinition getToolDefinition() { return DEFINITION; }

    @Override public String call(String input) {
        try {
            var args = input == null || input.length() > 1024 ? null : JSON.readTree(input);
            if (args != null && args.isObject() && args.size() == 1 && args.path("query").isTextual()) {
                String query = args.get("query").asText().strip();
                if (!query.isEmpty() && query.length() <= 160 && !query.contains("://")) {
                    return JSON.writeValueAsString(turn.discover(query));
                }
            }
        } catch (JsonProcessingException invalid) {
            // Invalid input must not be echoed into the next request.
        }
        return "{\"status\":\"INVALID_QUERY\",\"message\":\"Supply a short business goal only.\"}";
    }
}
