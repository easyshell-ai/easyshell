package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/** A turn-local projection of already authorized callbacks. Only the listed operations can be grouped. */
public final class OperationTool implements ToolCallback {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String INVALID = "{\"status\":\"INVALID_ARGUMENTS\"}";
    private record Group(String name, String description, List<String> members) {}

    // The same scoped list callback reads notes, plans and durable todos.
    private static final List<Group> GROUPS = List.of(
            new Group("notebook", "Project notes and plans. Shared within a cluster, otherwise local to this session.",
                    List.of("listProjectKnowledge", "saveProjectNote", "saveProjectPlan")),
            new Group("sessionTodos", "Project todos persist. Session todos are a separate working checklist.",
                    List.of("listProjectKnowledge", "saveProjectTodo", "updateProjectTodo", "readSessionTodos", "writeSessionTodos")),
            new Group("utilities", "Local time, math, text, data and encoding operations.",
                    List.of("getCurrentTime", "parseTime", "timeDiff", "calculate", "convertStorageUnit",
                            "extractByRegex", "diffText", "textStats", "convertFormat", "prettyPrintJson",
                            "extractJsonPath", "base64", "urlEncode", "hash")));

    private record Method(ToolCallback callback, ToolDefinition definition, JsonNode schema) {}
    private record Invocation(Method method, JsonNode arguments) {}
    private final Map<String, Method> methods;
    private final ToolDefinition definition;

    public static boolean member(String name) {
        return name != null && GROUPS.stream().anyMatch(group -> group.members().contains(name));
    }

    public static List<OperationTool> from(List<ToolCallback> allowed) {
        var available = new LinkedHashMap<String, Method>();
        for (var callback : allowed) {
            var definition = callback.getToolDefinition();
            String name = definition.name();
            if (!member(name)) continue;
            if (available.containsKey(name)) throw new IllegalStateException("Conflicting tool registration: " + name);
            try {
                var schema = JSON.readTree(definition.inputSchema());
                if (!"object".equals(schema.path("type").textValue())
                        || schema.has("properties") && !schema.get("properties").isObject()
                        || schema.has("required") && !schema.get("required").isArray()) {
                    throw new IllegalStateException("Invalid tool schema: " + name);
                }
                available.put(name, new Method(callback, definition, schema));
            } catch (JsonProcessingException invalid) {
                throw new IllegalStateException("Invalid tool schema: " + name, invalid);
            }
        }
        var result = new ArrayList<OperationTool>();
        for (var group : GROUPS) {
            var selected = new LinkedHashMap<String, Method>();
            for (var name : group.members()) {
                if (available.containsKey(name)) selected.put(name, available.get(name));
            }
            if (!selected.isEmpty()) result.add(new OperationTool(group, selected));
        }
        return List.copyOf(result);
    }

    private OperationTool(Group group, Map<String, Method> selected) {
        methods = Map.copyOf(selected);
        var schema = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("operation").add("arguments");
        var properties = schema.putObject("properties");
        var operations = properties.putObject("operation").put("type", "string").putArray("enum");
        var arguments = properties.putObject("arguments").put("type", "object").put("additionalProperties", false);
        var fields = arguments.putObject("properties");
        var signatures = new StringJoiner("; ", "Use only the selected operation's fields (? optional): ", "");
        var contracts = JSON.createArrayNode();
        // Keep the provider schema flat. Required and permitted fields depend on the selected operation.
        selected.forEach((name, method) -> {
            operations.add(name);
            contracts.addArray().add(name).add(method.definition().description()).add(method.definition().inputSchema());
            var signature = new StringJoiner(",", name + "(", ")");
            var required = method.schema().path("required");
            for (var field : method.schema().path("properties").properties()) {
                String key = field.getKey();
                signature.add(key + (requiredContains(required, key) ? "" : "?"));
                if (!(field.getValue() instanceof ObjectNode property)) {
                    throw new IllegalStateException("Invalid operation parameter: " + key);
                }
                var parameter = property.deepCopy();
                // A parameter description can refer to an operation outside the authorized set.
                parameter.remove("description");
                if (fields.has(key) && !fields.get(key).equals(parameter)) {
                    throw new IllegalStateException("Conflicting operation parameter: " + key);
                }
                fields.set(key, parameter);
            }
            signatures.add(signature.toString());
        });
        if (fields.has("operation")) fields.withObjectProperty("operation").put("description", "encode or decode");
        if (fields.has("todosJson")) fields.withObjectProperty("todosJson").put("description",
                "Replace the checklist with a JSON array of {text,state}. States: PENDING, IN_PROGRESS, COMPLETED, CANCELLED.");
        arguments.put("description", signatures.toString());
        // The registry hashes this projection. Bind even changes hidden by shared fields or abbreviated help.
        schema.put("description", "Contract SHA-256: " + digest(contracts.toString()));
        definition = ToolDefinition.builder().name(group.name()).description(group.description())
                .inputSchema(schema.toString()).build();
    }

    private static boolean requiredContains(JsonNode required, String key) {
        for (var name : required) if (key.equals(name.textValue())) return true;
        return false;
    }

    private static String digest(String contracts) {
        try {
            var bytes = MessageDigest.getInstance("SHA-256").digest(contracts.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override public ToolDefinition getToolDefinition() { return definition; }

    public boolean isRead(String input) {
        var invocation = parse(input);
        if (invocation == null) return false;
        return "utilities".equals(definition.name()) || switch (invocation.method().definition().name()) {
            case "listProjectKnowledge", "readSessionTodos" -> true;
            default -> false;
        };
    }

    @Override public String call(String input) {
        var invocation = parse(input);
        if ("notebook".equals(definition.name()) || "sessionTodos".equals(definition.name())) {
            var current = ServerToolInvocation.current();
            if (current != null && !definition.name().equals(current.toolName())) {
                ServerToolInvocation.report(ToolOutcome.Status.REJECTED, "NOTEBOOK_INVOCATION_INVALID");
                return INVALID;
            }
            if (invocation == null) ServerToolInvocation.report(ToolOutcome.Status.REJECTED, "INVALID_ARGUMENTS");
        }
        return invocation == null ? INVALID : invocation.method().callback().call(invocation.arguments().toString());
    }

    private Invocation parse(String input) {
        if (input == null) return null;
        try {
            var root = JSON.readTree(input);
            if (!root.isObject() || root.size() != 2 || !root.path("operation").isTextual()) return null;
            var method = methods.get(root.get("operation").textValue());
            var args = root.path("arguments");
            if (method == null || !args.isObject()) return null;
            for (var key : method.schema().path("required")) {
                if (!args.hasNonNull(key.textValue())) return null;
            }
            var fields = method.schema().path("properties");
            for (var arg : args.properties()) {
                if (!matches(fields.path(arg.getKey()), arg.getValue())) return null;
            }
            return new Invocation(method, args);
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    // The reviewed Spring input schemas contain scalars and arrays of strings.
    private static boolean matches(JsonNode field, JsonNode value) {
        return switch (field.path("type").asText()) {
            case "string" -> value.isTextual();
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isIntegralNumber() && value.canConvertToInt();
            case "number" -> value.isNumber() && Double.isFinite(value.doubleValue());
            case "array" -> {
                if (!value.isArray()) yield false;
                for (var item : value) if (!matches(field.path("items"), item)) yield false;
                yield true;
            }
            default -> false;
        };
    }
}
