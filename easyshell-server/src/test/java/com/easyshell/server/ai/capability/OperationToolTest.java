package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.tool.CalculatorTool;
import com.easyshell.server.ai.tool.DataFormatTool;
import com.easyshell.server.ai.tool.DateTimeTool;
import com.easyshell.server.ai.tool.EncodingTool;
import com.easyshell.server.ai.tool.ProjectKnowledgeTool;
import com.easyshell.server.ai.tool.SessionTodoTool;
import com.easyshell.server.ai.tool.TextProcessTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OperationToolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<ToolCallback> SPRING = List.of(ToolCallbacks.from(
            new ProjectKnowledgeTool(null, null, JSON), new SessionTodoTool(null, null, JSON),
            new DateTimeTool(), new CalculatorTool(), new TextProcessTool(), new DataFormatTool(JSON), new EncodingTool()));

    private static ToolCallback original(String name) {
        return SPRING.stream().filter(c -> c.getToolDefinition().name().equals(name)).findFirst().orElseThrow();
    }

    private record Probe(ToolDefinition definition, List<String> calls) implements ToolCallback {
        @Override public ToolDefinition getToolDefinition() { return definition; }
        @Override public String call(String input) {
            calls.add(definition.name());
            return input;
        }
    }

    private static JsonNode schema(OperationTool tool) throws Exception {
        return JSON.readTree(tool.getToolDefinition().inputSchema());
    }

    private static List<String> operations(OperationTool tool) throws Exception {
        var names = new ArrayList<String>();
        schema(tool).at("/properties/operation/enum").forEach(name -> names.add(name.textValue()));
        return names;
    }

    @Test void reviewedSpringMethodsHaveClosedDefinitionsInStableOrder() throws Exception {
        assertThat(SPRING).hasSize(21).allMatch(c -> OperationTool.member(c.getToolDefinition().name()));
        var tools = OperationTool.from(SPRING);
        assertThat(tools).extracting(c -> c.getToolDefinition().name())
                .containsExactly("notebook", "sessionTodos", "utilities");
        assertThat(operations(tools.get(0))).containsExactly("listProjectKnowledge", "saveProjectNote", "saveProjectPlan");
        assertThat(operations(tools.get(1))).containsExactly("listProjectKnowledge", "saveProjectTodo", "updateProjectTodo",
                "readSessionTodos", "writeSessionTodos");
        assertThat(operations(tools.get(2))).containsExactly("getCurrentTime", "parseTime", "timeDiff", "calculate",
                "convertStorageUnit", "extractByRegex", "diffText", "textStats", "convertFormat", "prettyPrintJson",
                "extractJsonPath", "base64", "urlEncode", "hash");
        for (var tool : tools) {
            var root = schema(tool);
            assertThat(root.path("type").asText()).isEqualTo("object");
            assertThat(root.path("required")).extracting(JsonNode::asText).containsExactly("operation", "arguments");
            assertThat(root.path("additionalProperties").asBoolean(true)).isFalse();
            assertThat(root.at("/properties/arguments/additionalProperties").asBoolean(true)).isFalse();
            assertThat(root.toString()).doesNotContain("oneOf", "anyOf", "$ref", "$defs");
        }
        assertThat(schema(tools.get(1)).at("/properties/arguments/properties/dependsOn/items/type").textValue())
                .isEqualTo("string");
        var reversed = new ArrayList<>(SPRING);
        Collections.reverse(reversed);
        assertThat(OperationTool.from(reversed)).extracting(c -> c.getToolDefinition().inputSchema())
                .containsExactlyElementsOf(tools.stream().map(c -> c.getToolDefinition().inputSchema()).toList());
    }

    @Test void permissionSubsetDoesNotAdvertiseOrInvokeOtherOperations() throws Exception {
        var calls = new ArrayList<String>();
        var unrelated = new Probe(ToolDefinition.builder().name("executeScript").description("outside")
                .inputSchema("{\"type\":\"object\"}").build(), calls);
        assertThat(OperationTool.from(List.of(unrelated))).isEmpty();
        for (var name : List.of("executeScript", "pinExperience", "utilities", "notebook", "sessionTodos", "Base64")) {
            assertThat(OperationTool.member(name)).isFalse();
        }
        var allowed = new Probe(original("saveProjectTodo").getToolDefinition(), calls);
        var tools = OperationTool.from(List.of(allowed, unrelated));
        assertThat(tools).hasSize(1);
        var todos = tools.get(0);
        assertThat(operations(todos)).containsExactly("saveProjectTodo");
        assertThat(todos.getToolDefinition().inputSchema()).doesNotContain("executeScript", "saveProjectPlan",
                "listProjectKnowledge", "updateProjectTodo", "todosJson", "completed");
        rejected(todos, "{\"operation\":\"executeScript\",\"arguments\":{}}");
        rejected(todos, "{\"operation\":\"listProjectKnowledge\",\"arguments\":{}}");
        assertThat(calls).isEmpty();
        assertThatThrownBy(() -> OperationTool.from(List.of(allowed, original("saveProjectTodo"))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void sharedProjectListAndSessionChecklistKeepTheirExactDelegatesAndEffects() {
        var calls = new ArrayList<String>();
        var tools = OperationTool.from(SPRING.stream().<ToolCallback>map(c -> new Probe(c.getToolDefinition(), calls)).toList());
        var notebook = tools.get(0);
        var todos = tools.get(1);
        check(notebook, "listProjectKnowledge", "{}", true);
        check(todos, "listProjectKnowledge", "{}", true);
        check(todos, "readSessionTodos", "{}", true);
        check(todos, "writeSessionTodos", "{\"todosJson\":\"[]\"}", false);
        check(todos, "saveProjectTodo", "{\"title\":\"task\"}", false);
        check(todos, "updateProjectTodo", "{\"todoId\":\"abcd\",\"completed\":false,\"dependsOn\":[\"efgh\"]}", false);
        check(notebook, "saveProjectNote", "{\"title\":\"  fact  \",\"body\":\"data\"}", false);
        check(notebook, "saveProjectPlan", "{\"title\":\"plan\",\"body\":\"steps\"}", false);
        rejected(notebook, "{\"operation\":\"readSessionTodos\",\"arguments\":{}}");
        assertThat(calls).containsExactly("listProjectKnowledge", "listProjectKnowledge", "readSessionTodos",
                "writeSessionTodos", "saveProjectTodo", "updateProjectTodo", "saveProjectNote", "saveProjectPlan");
    }

    private static void check(OperationTool tool, String name, String args, boolean read) {
        String input = "{\"operation\":\"" + name + "\",\"arguments\":" + args + "}";
        assertThat(tool.isRead(input)).isEqualTo(read);
        assertThat(tool.call(input)).isEqualTo(args);
    }

    @Test void nestedEncodingOperationSurvivesRealSpringInvocation() {
        var tool = OperationTool.from(SPRING).get(2);
        String args = "{\"input\":\"hello\",\"operation\":\"encode\"}";
        String input = "{\"operation\":\"base64\",\"arguments\":" + args + "}";
        assertThat(tool.isRead(input)).isTrue();
        assertThat(tool.call(input)).isEqualTo(original("base64").call(args)).contains("aGVsbG8=");
    }

    @Test void malformedAndCrossOperationArgumentsCannotReachAnyDelegate() {
        var calls = new ArrayList<String>();
        var tools = OperationTool.from(SPRING.stream().<ToolCallback>map(c -> new Probe(c.getToolDefinition(), calls)).toList());
        var todos = tools.get(1);
        for (String invalid : new String[]{null, "", "{", "[]", "null", "{}", "{\"operation\":\"readSessionTodos\"}",
                "{\"operation\":1,\"arguments\":{}}", "{\"operation\":\"readSessionTodos\",\"arguments\":[]}",
                "{\"operation\":\"readSessionTodos\",\"arguments\":{},\"extra\":true}",
                "{\"operation\":\"readSessionTodos\",\"arguments\":{}} {}",
                "{\"operation\":\"readSessionTodos\",\"operation\":\"listProjectKnowledge\",\"arguments\":{}}",
                "{\"operation\":\"readSessionTodos\",\"arguments\":{\"todosJson\":\"[]\"}}",
                "{\"operation\":\"writeSessionTodos\",\"arguments\":{\"todosJson\":[]}}",
                "{\"operation\":\"saveProjectTodo\",\"arguments\":{\"title\":\"a\",\"title\":\"b\"}}",
                "{\"operation\":\"saveProjectTodo\",\"arguments\":{\"title\":\"a\",\"completed\":true}}",
                "{\"operation\":\"updateProjectTodo\",\"arguments\":{\"title\":\"a\"}}",
                "{\"operation\":\"updateProjectTodo\",\"arguments\":{\"todoId\":null}}",
                "{\"operation\":\"updateProjectTodo\",\"arguments\":{\"todoId\":\"abcd\",\"completed\":1}}",
                "{\"operation\":\"updateProjectTodo\",\"arguments\":{\"todoId\":\"abcd\",\"dependsOn\":[4]}}"}) {
            rejected(todos, invalid);
        }
        var utilities = tools.get(2);
        rejected(utilities, "{\"operation\":\"base64\",\"arguments\":{\"input\":\"test\"}}");
        rejected(utilities, "{\"operation\":\"extractByRegex\",\"arguments\":{\"text\":\"x\",\"regex\":\"x\",\"group\":1.5}}");
        rejected(utilities, "{\"operation\":\"convertStorageUnit\",\"arguments\":{\"fromUnit\":\"B\",\"toUnit\":\"KB\",\"value\":\"3\"}}");
        assertThat(calls).isEmpty();
    }

    private static void rejected(OperationTool tool, String input) {
        assertThat(tool.isRead(input)).as("read classification for %s", input).isFalse();
        assertThat(tool.call(input)).as("response for %s", input).isEqualTo("{\"status\":\"INVALID_ARGUMENTS\"}");
    }

    @Test void evenOmittedParameterHelpChangesTheBoundContract() throws Exception {
        var note = original("saveProjectNote");
        var original = note.getToolDefinition();
        var schema = JSON.readTree(original.inputSchema());
        ((com.fasterxml.jackson.databind.node.ObjectNode) schema.at("/properties/title")).put("description", "revised");
        var changed = new Probe(ToolDefinition.builder().name(original.name()).description(original.description())
                .inputSchema(schema.toString()).build(), new ArrayList<>());
        var before = schema(OperationTool.from(List.of(note)).get(0));
        var after = schema(OperationTool.from(List.of(changed)).get(0));
        assertThat(after.path("properties")).isEqualTo(before.path("properties"));
        assertThat(after).isNotEqualTo(before);
    }
}
