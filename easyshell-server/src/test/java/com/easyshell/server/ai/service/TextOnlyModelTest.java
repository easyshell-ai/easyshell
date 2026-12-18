package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.AnthropicCitationDocument;
import org.springframework.ai.anthropic.AnthropicSkillContainer;
import org.springframework.ai.anthropic.AnthropicWebSearchTool;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class TextOnlyModelTest {
    private final ChatModel model = mock(ChatModel.class);
    private final Prompt prompt = new Prompt("input");

    @Test
    void preservesThePromptAndRawTextWithOrWithoutAProviderFinishReason() {
        var message = new AssistantMessage("  first\r\n  second\n");
        var options = AnthropicChatOptions.builder().model("fixture").build();
        var request = new Prompt("input", options);
        when(model.getDefaultOptions()).thenReturn(options);
        when(model.call(same(request))).thenReturn(new ChatResponse(List.of(new Generation(message))),
                new ChatResponse(List.of(new Generation(message, ChatGenerationMetadata.builder().finishReason("end_turn").build()))));
        assertThat(TextOnlyModel.call(model, request)).isEqualTo(message.getText());
        assertThat(TextOnlyModel.call(model, request)).isEqualTo(message.getText());
        verify(model, times(2)).call(same(request));
    }

    static Stream<ChatOptions> bindings() {
        return Stream.of(ToolCallingChatOptions.builder().toolCallbacks(mock(ToolCallback.class)).build(),
                OpenAiChatOptions.builder().extraBody(Map.of("tools", List.of(Map.of("type", "web_search")))).build(),
                OpenAiChatOptions.builder().toolChoice("required").build(),
                AnthropicChatOptions.builder().webSearchTool(new AnthropicWebSearchTool()).build(),
                AnthropicChatOptions.builder().skillContainer(mock(AnthropicSkillContainer.class)).build(),
                AnthropicChatOptions.builder().citationDocuments(List.of(mock(AnthropicCitationDocument.class))).build());
    }

    @ParameterizedTest
    @MethodSource("bindings")
    void rejectsEitherSourceOfBindingsBeforeCalling(ChatOptions unsafe) {
        var clean = ToolCallingChatOptions.builder().build();
        when(model.getDefaultOptions()).thenReturn(unsafe, clean);
        assertThatThrownBy(() -> TextOnlyModel.call(model, new Prompt("input", clean)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TextOnlyModel.call(model, new Prompt("input", unsafe)))
                .isInstanceOf(IllegalStateException.class);
        verify(model, never()).call(any(Prompt.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"length", "MAX_TOKENS", "content_filter", "tool_use", "unexpected"})
    void rejectsIncompleteOrUnrecognizedFinishesEvenWithPlausibleText(String finish) {
        var metadata = ChatGenerationMetadata.builder().finishReason(finish).build();
        rejects(new ChatResponse(List.of(new Generation(new AssistantMessage("plausible"), metadata))));
    }

    static Stream<ChatResponse> invalidReplies() {
        var normal = new Generation(new AssistantMessage("first"));
        var tool = AssistantMessage.builder().content("with tool").toolCalls(List.of(
                new AssistantMessage.ToolCall("id", "function", "unexpected", "{}"))).build();
        var media = AssistantMessage.builder().content("with media").media(List.of(mock(Media.class))).build();
        return Stream.of(null, new ChatResponse(List.of()), new ChatResponse(List.of(normal, normal)),
                new ChatResponse(List.of(new Generation(null))),
                new ChatResponse(List.of(new Generation(new AssistantMessage(" \n")))),
                new ChatResponse(List.of(new Generation(tool))), new ChatResponse(List.of(new Generation(media))));
    }

    @ParameterizedTest
    @MethodSource("invalidReplies")
    void rejectsEmptyAmbiguousOrMixedReplies(ChatResponse reply) {
        rejects(reply);
    }

    private void rejects(ChatResponse reply) {
        when(model.call(prompt)).thenReturn(reply);
        assertThatThrownBy(() -> TextOnlyModel.call(model, prompt)).isInstanceOf(TextOnlyModel.InvalidResponseException.class);
        verify(model).call(any(Prompt.class));
    }
}
