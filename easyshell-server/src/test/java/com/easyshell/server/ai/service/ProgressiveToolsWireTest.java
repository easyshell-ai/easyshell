package com.easyshell.server.ai.service;

import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.tool.CalculatorTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.support.ToolCallbacks;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class ProgressiveToolsWireTest {
    private static final String QUESTION = "hello";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void onlyTheNextRequestAdvertisesExplicitlyDiscoveredTools() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(json.readTree(exchange.getRequestBody()));
                String choice = requests.size() == 1 ? """
                        {"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                         "tool_calls":[{"id":"find","type":"function","function":{"name":"manageTools",
                         "arguments":"{\\"operation\\":\\"bind\\",\\"ids\\":[\\"calculate\\"]}"}}]}}
                        """ : """
                        {"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"done"}}
                        """;
                byte[] reply = """
                        {"id":"fixture","object":"chat.completion","created":1,"model":"fixture-model",
                         "choices":[%s],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                        """.formatted(choice).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        try {
            var model = OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .apiKey("synthetic-key").model("fixture-model").timeout(Duration.ofSeconds(5)).build()).build();
            var turn = newTurn(true);
            var first = turn.freeze();
            var beforeDispatch = turn.state();
            var user = new UserMessage(QUESTION);
            var output = model.call(new Prompt(List.of(user), ChatModelFactory.toolChatOptions(model, first.callbacks())))
                    .getResult().getOutput();

            // Spring must return the native call without executing discovery or issuing a follow-up.
            assertThat(requests).hasSize(1);
            assertThat(turn.state()).isEqualTo(beforeDispatch);
            assertThat(output.getToolCalls()).hasSize(1);
            var call = output.getToolCalls().get(0);
            assertThat(call.name()).isEqualTo("manageTools");
            String result = first.dispatch().get(call.name()).call(call.arguments());
            var reply = ToolResponseMessage.builder().responses(List.of(
                    new ToolResponseMessage.ToolResponse(call.id(), call.name(), result))).build();
            model.call(new Prompt(List.of(user, output, reply),
                    ChatModelFactory.toolChatOptions(model, turn.freeze().callbacks())));
            model.call(new Prompt(QUESTION, ChatModelFactory.toolChatOptions(model, turn.freeze().callbacks())));
            var disabled = newTurn(false).freeze();
            model.call(new Prompt(QUESTION, ChatModelFactory.toolChatOptions(model, disabled.callbacks())));

            assertThat(requests).hasSize(4);
            var core = requests.get(0).path("tools");
            assertThat(core).extracting(tool -> tool.at("/function/name").asText()).containsExactly(
                    "searchSiteRecords", "readSiteRecord", "searchKnowledge", "readKnowledgeBlock", "toolCatalog", "manageTools");
            var expanded = requests.get(1).path("tools");
            assertThat(expanded).hasSize(7).containsSubsequence(core);
            assertThat(expanded.at("/6/function/name").asText()).isEqualTo("calculate");
            assertThat(expanded).allSatisfy(tool -> {
                assertThat(tool.path("type").asText()).isEqualTo("function");
                assertThat(tool.at("/function/description").asText()).isNotBlank();
                assertThat(tool.at("/function/parameters/type").asText()).isEqualTo("object");
            });
            for (String field : List.of("actor", "actorId", "userId", "session", "sessionId", "sourceIp", "targetAgentIds")) {
                assertThat(expanded.findValues(field)).as("server-only field %s", field).isEmpty();
            }
            assertThat(expanded.toString()).doesNotContain("private-session");
            assertThat(core.at("/5/function/parameters/required"))
                    .extracting(node -> node.asText()).containsExactly("operation");
            assertThat(core.at("/5/function/parameters/minProperties").asInt()).isEqualTo(2);
            for (var field : List.of("ids", "groupIds")) {
                assertThat(core.at("/5/function/parameters/properties/" + field + "/items/type").asText()).isEqualTo("string");
            }
            assertOptionalFilters(core.at("/0/function/parameters"));
            assertThat(requests.get(2).path("tools")).isEqualTo(expanded);
            assertThat(requests.get(3).has("tools")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    private TurnToolContext newTurn(boolean enabled) {
        var request = new OrchestratorRequest();
        request.setUserId(17L);
        request.setSessionId("private-session");
        request.setToolContext(new AiToolContext(17L, null, "private-session", new AiToolContext.Global()));
        request.setSiteInteractive(true);
        request.setEnableTools(enabled);
        request.setUserMessage(QUESTION);
        // A neutral question binds the real read callbacks without prefetching any records.
        var assistant = new AssistantTools(null, null, null, json, "UTC");
        var registry = new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.GLOBAL);
        if (enabled) registry.register(Origin.CALCULATOR, ToolCallbacks.from(new CalculatorTool()));
        for (var callback : assistant.prepare(request).callbacks()) {
            var origin = switch (callback.getToolDefinition().name()) {
                case "searchSiteRecords", "readSiteRecord" -> Origin.SITE;
                case "searchKnowledge", "readKnowledgeBlock" -> Origin.LOCAL_KNOWLEDGE;
                default -> throw new AssertionError(callback.getToolDefinition().name());
            };
            registry.register(origin, callback);
        }
        return new TurnToolContext(registry, enabled, null);
    }

    private static void assertOptionalFilters(JsonNode search) {
        assertThat(search.path("required")).extracting(JsonNode::asText).containsExactlyInAnyOrder("domain", "basis");
        var filters = search.at("/properties/filters");
        assertThat(filters.path("type").asText()).isEqualTo("object");
        assertThat(filters.path("required")).isEmpty();
        assertThat(filters.path("properties")).hasSize(5);
        for (String id : List.of("generation", "operatorId", "planId", "probeId")) {
            assertThat(filters.at("/properties/" + id + "/type").asText()).isEqualTo("integer");
        }
        assertThat(filters.at("/properties/status/type").asText()).isEqualTo("string");
    }
}
