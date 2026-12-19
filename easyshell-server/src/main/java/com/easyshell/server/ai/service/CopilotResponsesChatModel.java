package com.easyshell.server.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.content.MediaContent;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.util.*;

/**
 * ChatModel implementation for GitHub Copilot models that require the /responses endpoint
 * (e.g. gpt-5.4, gpt-5.3-codex). Translates Spring AI messages to the OpenAI Responses API
 * format and converts streamed SSE events back to ChatResponse objects.
 */
@Slf4j
public class CopilotResponsesChatModel implements ChatModel {

    private final String baseUrl;
    private final String bearerToken;
    private final String model;
    private final ObjectMapper objectMapper;
    private final WebClient webClient;
    private final Integer maxOutputTokens;

    @Override
    public ToolCallingChatOptions getDefaultOptions() {
        return ToolCallingChatOptions.builder().model(model).maxTokens(maxOutputTokens).build();
    }

    static ModelCapabilities transportCapabilities(ModelCapabilities declared) {
        return new ModelCapabilities(declared.maxTools(), declared.contextWindow(), declared.maxOutputTokens(),
                false, false, declared.chat());
    }

    public CopilotResponsesChatModel(String baseUrl, String bearerToken, String model) {
        this(baseUrl, bearerToken, model, null);
    }

    public CopilotResponsesChatModel(String baseUrl, String bearerToken, String model, Integer maxOutputTokens) {
        this.maxOutputTokens = maxOutputTokens;
        this.baseUrl = baseUrl;
        this.bearerToken = bearerToken;
        this.model = model;
        this.objectMapper = new ObjectMapper();
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("Authorization", "Bearer " + bearerToken)
                .defaultHeader("Content-Type", "application/json")
                .defaultHeader("Accept", "text/event-stream")
                .defaultHeader("Editor-Version", "vscode/1.80.1")
                .defaultHeader("Editor-Plugin-Version", "copilot.vim/1.16.0")
                .defaultHeader("Copilot-Integration-Id", "vscode-chat")
                .defaultHeader("User-Agent", "EasyShell/1.2.0")
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        StringBuilder fullText = new StringBuilder();
        Map<String, ToolOutput> calls = new LinkedHashMap<>();
        ChatResponse last = stream(prompt).doOnNext(chunk -> {
            AssistantMessage output = chunk.getResult().getOutput();
            if (output.getText() != null) fullText.append(output.getText());
            for (var call : output.getToolCalls()) {
                ToolOutput tool = calls.computeIfAbsent(call.id(), id -> new ToolOutput(id, call.name()));
                tool.arguments.append(call.arguments());
            }
        }).blockLast();
        AssistantMessage msg = AssistantMessage.builder().content(fullText.toString())
                .toolCalls(calls.values().stream().map(tool -> tool.chunk(tool.arguments.toString())).toList()).build();
        return new ChatResponse(List.of(new Generation(msg, last.getResult().getMetadata())), last.getMetadata());
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.defer(() -> streamRequest(prompt));
    }

    private Flux<ChatResponse> streamRequest(Prompt prompt) {
        ObjectNode requestBody = buildRequestBody(prompt);
        String requestJson;
        try {
            requestJson = objectMapper.writeValueAsString(requestBody);
        } catch (Exception e) {
            return Flux.error(new RuntimeException("Failed to serialize Responses API request", e));
        }

        log.debug("Copilot Responses API request to {}/responses: model={}", baseUrl, model);

        ResponseState state = new ResponseState();
        return webClient.post()
                .uri("/responses")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(requestJson)
                .retrieve()
                .onStatus(status -> status.isError(), response -> response.releaseBody()
                        .thenReturn(new ResponsesApiException("Copilot Responses API HTTP request failed")))
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .concatMap(event -> parseEvent(event.data(), state))
                .concatWith(Flux.defer(() -> state.completed ? Flux.empty()
                        : Flux.error(new ResponsesApiException("Copilot Responses API stream ended before completion"))))
                // Neither exception messages nor causes may retain upstream response bodies.
                .onErrorMap(e -> e instanceof ResponsesApiException ? e
                        : new ResponsesApiException("Copilot Responses API stream failed"));
    }

    private Flux<ChatResponse> parseEvent(String data, ResponseState state) {
        if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) return Flux.empty();
        try {
            JsonNode event = objectMapper.readTree(data);
            String eventType = event.path("type").asText("");
            List<ChatResponse> chunks = new ArrayList<>();
            if (state.completed) throw new ResponsesApiException("Copilot Responses API event after completion");
            switch (eventType) {
                case "response.output_text.delta" -> state.text(event, event.path("delta").asText(""), false, chunks);
                case "response.output_text.done" -> state.text(event, event.path("text").asText(""), true, chunks);
                case "response.output_item.added", "response.output_item.done" -> state.item(event.path("item"),
                        event.path("output_index").asInt(0), eventType.endsWith(".done"), chunks);
                case "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                    ToolOutput tool = state.items.get(event.path("item_id").textValue());
                    if (tool == null) throw new ResponsesApiException("Copilot Responses API unknown tool item");
                    if (event.has("name") && !tool.name.equals(event.path("name").textValue())
                            || event.has("call_id") && !tool.id.equals(event.path("call_id").textValue())) {
                        throw new ResponsesApiException("Copilot Responses API inconsistent argument identity");
                    }
                    state.arguments(tool, event.path(eventType.endsWith(".done") ? "arguments" : "delta").asText(""),
                            eventType.endsWith(".done"), chunks);
                }
                case "response.failed", "response.incomplete", "response.cancelled", "error" ->
                        throw new ResponsesApiException("Copilot Responses API response failed");
                case "response.completed" -> {
                    JsonNode response = event.path("response");
                    int index = 0;
                    for (JsonNode item : response.path("output")) state.item(item, index++, true, chunks);
                    if (response.hasNonNull("error") || (response.has("status") || !state.calls.isEmpty())
                            && !"completed".equals(response.path("status").textValue())) {
                        throw new ResponsesApiException("Copilot Responses API response failed");
                    }
                    var metadata = ChatResponseMetadata.builder().id(response.path("id").asText(""))
                            .model(response.path("model").asText(model));
                    attachReportedUsage(metadata, response.path("usage"));
                    chunks.add(new ChatResponse(List.of(new Generation(new AssistantMessage(""),
                            ChatGenerationMetadata.builder().finishReason(state.calls.isEmpty() ? "stop" : "tool_calls").build())),
                            metadata.build()));
                    state.completed = true;
                }
                default -> { }
            }
            return Flux.fromIterable(chunks);
        } catch (Exception e) {
            return Flux.error(new ResponsesApiException("Copilot Responses API event is invalid"));
        }
    }

    private void attachReportedUsage(ChatResponseMetadata.Builder metadata, JsonNode usage) {
        JsonNode input = usage.path("input_tokens");
        JsonNode output = usage.path("output_tokens");
        JsonNode total = usage.path("total_tokens");
        if (!tokenCount(input) || !tokenCount(output) || !tokenCount(total)
                || input.longValue() + output.longValue() != total.longValue()) return;
        metadata.usage(new DefaultUsage(input.intValue(), output.intValue(), total.intValue(),
                objectMapper.convertValue(usage, Map.class)));
    }

    private static boolean tokenCount(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
    }

    private static ChatResponse chunk(String text, List<AssistantMessage.ToolCall> calls) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).toolCalls(calls).build())));
    }

    private static String remainder(StringBuilder emitted, String value) {
        if (!value.startsWith(emitted.toString())) {
            throw new ResponsesApiException("Copilot Responses API inconsistent final output");
        }
        return value.substring(emitted.length());
    }

    private static final class ToolOutput {
        final String id;
        final String name;
        final StringBuilder arguments = new StringBuilder();
        boolean argumentsDone;

        ToolOutput(String id, String name) { this.id = id; this.name = name; }

        AssistantMessage.ToolCall chunk(String args) {
            return new AssistantMessage.ToolCall(id, "function", name, args);
        }
    }

    /** Created inside defer: neither concurrent requests nor repeat subscriptions share item IDs. */
    private static final class ResponseState {
        final Map<String, ToolOutput> items = new HashMap<>();
        final Map<String, ToolOutput> calls = new LinkedHashMap<>();
        final Map<String, StringBuilder> texts = new HashMap<>();
        final Map<String, Integer> outputIndexes = new HashMap<>();
        boolean completed;

        void text(JsonNode event, String value, boolean full, List<ChatResponse> chunks) {
            String itemId = event.path("item_id").asText("");
            int index = event.path("output_index").asInt(outputIndexes.getOrDefault(itemId, 0));
            String key = index + ":" + event.path("content_index").asInt(0);
            StringBuilder emitted = texts.computeIfAbsent(key, ignored -> new StringBuilder());
            String delta = full ? remainder(emitted, value) : value;
            emitted.append(delta);
            if (!delta.isEmpty()) chunks.add(chunk(delta, List.of()));
        }

        void arguments(ToolOutput tool, String value, boolean full, List<ChatResponse> chunks) {
            if (tool.argumentsDone && (!full || !value.contentEquals(tool.arguments))) {
                throw new ResponsesApiException("Copilot Responses API arguments after completion");
            }
            String delta = full ? remainder(tool.arguments, value) : value;
            tool.arguments.append(delta);
            tool.argumentsDone = full;
            if (!delta.isEmpty()) chunks.add(chunk("", List.of(tool.chunk(delta))));
        }

        void item(JsonNode item, int index, boolean full, List<ChatResponse> chunks) {
            String itemId = item.path("id").asText("");
            boolean function = "function_call".equals(item.path("type").textValue());
            Integer previous = outputIndexes.put(itemId, index);
            if (previous != null && (function != items.containsKey(itemId) || function && previous != index)) {
                throw new ResponsesApiException("Copilot Responses API inconsistent output item");
            }
            if (function) {
                String callId = item.path("call_id").textValue();
                String name = item.path("name").textValue();
                if (!item.path("id").isTextual() || itemId.isBlank() || callId == null || callId.isBlank()
                        || name == null || name.isBlank()) {
                    throw new ResponsesApiException("Copilot Responses API invalid tool item");
                }
                ToolOutput tool = calls.get(callId);
                // Both keys must be new or resolve to the same immutable call identity.
                if (items.get(itemId) != tool || tool != null && !tool.name.equals(name)) {
                    throw new ResponsesApiException("Copilot Responses API inconsistent tool identity");
                }
                if (tool == null) {
                    tool = new ToolOutput(callId, name);
                    calls.put(callId, tool);
                    items.put(itemId, tool);
                    chunks.add(chunk("", List.of(tool.chunk(""))));
                }
                if (!item.path("arguments").asText("").isEmpty()) {
                    arguments(tool, item.path("arguments").asText(), full, chunks);
                }
            } else if ("message".equals(item.path("type").asText())) {
                int contentIndex = 0;
                for (JsonNode part : item.path("content")) {
                    if ("output_text".equals(part.path("type").asText())) {
                        StringBuilder emitted = texts.computeIfAbsent(index + ":" + contentIndex, ignored -> new StringBuilder());
                        String delta = remainder(emitted, part.path("text").asText(""));
                        emitted.append(delta);
                        if (!delta.isEmpty()) chunks.add(chunk(delta, List.of()));
                    }
                    contentIndex++;
                }
            }
        }
    }

    /** Stable public failure type, deliberately containing no upstream payload or cause. */
    public static final class ResponsesApiException extends RuntimeException {
        private ResponsesApiException(String message) {
            super(message);
        }
    }

    private ObjectNode buildRequestBody(Prompt prompt) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model);
        body.put("stream", true);
        body.put("store", false);
        if (maxOutputTokens != null) body.put("max_output_tokens", maxOutputTokens);
        if (prompt.getOptions() instanceof ToolCallingChatOptions options
                && options.getToolCallbacks() != null && !options.getToolCallbacks().isEmpty()) {
            ArrayNode tools = body.putArray("tools");
            for (var callback : options.getToolCallbacks()) {
                var definition = callback.getToolDefinition();
                ObjectNode tool = tools.addObject();
                tool.put("type", "function");
                tool.put("name", definition.name());
                tool.put("description", definition.description());
                // Spring tool schemas can contain optional fields; preserve their declared semantics.
                tool.put("strict", false);
                try {
                    JsonNode schema = objectMapper.readTree(definition.inputSchema());
                    if (schema == null || !schema.isObject()) throw new IllegalArgumentException();
                    tool.set("parameters", schema);
                } catch (Exception e) {
                    throw new ResponsesApiException("Copilot Responses API invalid tool schema");
                }
            }
        }

        ArrayNode input = objectMapper.createArrayNode();
        List<Message> messages = prompt.getInstructions();

        for (Message message : messages) {
            if (message instanceof MediaContent content && !content.getMedia().isEmpty()) {
                throw new ResponsesApiException("Copilot Responses API adapter does not support media input");
            }
            MessageType type = message.getMessageType();

            switch (type) {
                case SYSTEM -> {
                    if (body.path("instructions").isMissingNode()) {
                        body.put("instructions", message.getText());
                    } else {
                        body.put("instructions", body.get("instructions").asText() + "\n\n" + message.getText());
                    }
                }
                case USER -> {
                    ObjectNode item = objectMapper.createObjectNode();
                    item.put("type", "message");
                    item.put("role", "user");
                    ArrayNode content = objectMapper.createArrayNode();
                    ObjectNode textPart = objectMapper.createObjectNode();
                    textPart.put("type", "input_text");
                    textPart.put("text", message.getText());
                    content.add(textPart);
                    item.set("content", content);
                    input.add(item);
                }
                case ASSISTANT -> {
                    if (message instanceof AssistantMessage assistantMsg) {
                        if (assistantMsg.hasToolCalls()) {
                            for (AssistantMessage.ToolCall tc : assistantMsg.getToolCalls()) {
                                ObjectNode funcCall = objectMapper.createObjectNode();
                                funcCall.put("type", "function_call");
                                funcCall.put("call_id", tc.id());
                                funcCall.put("name", tc.name());
                                funcCall.put("arguments", tc.arguments());
                                input.add(funcCall);
                            }
                        }
                        String text = assistantMsg.getText();
                        if (text != null && !text.isEmpty()) {
                            ObjectNode item = objectMapper.createObjectNode();
                            item.put("type", "message");
                            item.put("role", "assistant");
                            ArrayNode content = objectMapper.createArrayNode();
                            ObjectNode textPart = objectMapper.createObjectNode();
                            textPart.put("type", "output_text");
                            textPart.put("text", text);
                            content.add(textPart);
                            item.set("content", content);
                            input.add(item);
                        }
                    }
                }
                case TOOL -> {
                    if (message instanceof org.springframework.ai.chat.messages.ToolResponseMessage toolMsg) {
                        for (var resp : toolMsg.getResponses()) {
                            ObjectNode funcOutput = objectMapper.createObjectNode();
                            funcOutput.put("type", "function_call_output");
                            funcOutput.put("call_id", resp.id());
                            funcOutput.put("output", resp.responseData() != null ? resp.responseData() : "");
                            input.add(funcOutput);
                        }
                    }
                }
            }
        }

        body.set("input", input);

        if (!body.has("instructions")) {
            body.put("instructions", "");
        }

        return body;
    }
}
