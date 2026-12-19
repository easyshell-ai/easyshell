package com.easyshell.server.ai.capability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Local catalog search. No target arguments, remote enumeration or generic invocation surface. */
final class CapabilityDiscoveryTool implements ToolCallback {
    private static final ObjectMapper JSON = new ObjectMapper().enable(
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> FILTERS = Set.of("module", "group", "id", "connectionId", "cursor", "limit");
    private static final Set<String> CHANGES = Set.of("operation", "ids", "groupIds");
    private static final ToolDefinition CATALOG = ToolDefinition.builder()
            .name("toolCatalog")
            .description("Browse eligible modules, groups and tools with minimum modes and bindings. "
                    + "Filter by exact module, group, tool id or MCP connectionId. Pass nextCursor as cursor with the same filters to continue.")
            .inputSchema("""
                    {"type":"object","properties":{
                      "module":{"type":"string","minLength":1},"group":{"type":"string","minLength":1},
                      "id":{"type":"string","minLength":1},"connectionId":{"type":"string","minLength":1},
                      "cursor":{"type":"string","minLength":1},
                      "limit":{"type":"integer","minimum":1,"default":20}},"additionalProperties":false}
                    """).build();
    private static final ToolDefinition MANAGE = ToolDefinition.builder()
            .name("manageTools")
            .description("Bind or unbind known tool ids, groupIds or both in one change. No prior catalog call required. "
                    + "Groups include all eligible members. Use exact tool ids for MCP. Discovery controls stay available. "
                    + "NEXT_STEP means continue immediately with the newly offered tools in the same turn; do not wait for a user message.")
            .inputSchema("""
                    {"type":"object","properties":{"operation":{"type":"string","enum":["bind","unbind"]},
                     "ids":{"type":"array","items":{"type":"string","minLength":1},"minItems":1},
                     "groupIds":{"type":"array","items":{"type":"string","minLength":1},"minItems":1}},
                     "required":["operation"],"minProperties":2,"additionalProperties":false}
                    """).build();
    private final TurnToolContext turn;
    private final boolean manage;

    CapabilityDiscoveryTool(TurnToolContext turn, boolean manage) {
        this.turn = turn;
        this.manage = manage;
    }

    @Override public ToolDefinition getToolDefinition() { return manage ? MANAGE : CATALOG; }

    @Override public String call(String input) {
        try {
            var args = input == null ? null : JSON.readTree(input);
            if (args == null || !args.isObject()) return INVALID;
            if (manage) {
                if (!args.path("operation").isTextual() || args.size() < 2
                        || args.properties().stream().anyMatch(arg -> !CHANGES.contains(arg.getKey()))) return INVALID;
                var ids = ids(args.get("ids"));
                var groups = ids(args.get("groupIds"));
                if (ids == null || groups == null) return INVALID;
                return JSON.writeValueAsString(turn.manage(args.path("operation").textValue(), ids, groups));
            }
            for (var arg : args.properties()) {
                var value = arg.getValue();
                if (!FILTERS.contains(arg.getKey())) return INVALID;
                if (arg.getKey().equals("limit")) {
                    if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1) return INVALID;
                } else if (!value.isTextual() || value.textValue().isBlank()) return INVALID;
            }
            return JSON.writeValueAsString(turn.catalog(new ToolCatalog.Query(
                    args.path("module").textValue(), args.path("group").textValue(), args.path("id").textValue(),
                    args.path("connectionId").textValue(), args.path("cursor").textValue(),
                    args.path("limit").asInt(ToolCatalog.Query.FIRST.limit()))));
        } catch (JsonProcessingException invalid) {
            return INVALID;
        }
    }

    private static List<String> ids(JsonNode input) {
        if (input == null) return List.of();
        if (!input.isArray() || input.isEmpty()) return null;
        var ids = new ArrayList<String>();
        for (var id : input) {
            if (!id.isTextual() || id.textValue().isBlank()) return null;
            ids.add(id.textValue());
        }
        return ids;
    }

    private static final String INVALID = "{\"status\":\"INVALID_ARGUMENTS\"}";
}
