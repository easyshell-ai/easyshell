package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatModelFactoryReasoningEffortTest {

    @Test
    void appliesReasoningEffortToOpenAiOptionsAndIgnoresInvalidValues() {
        ChatModel model = mock(ChatModel.class);
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("o3-mini").build());

        var high = (OpenAiChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), "high");
        assertThat(high.getReasoningEffort()).isEqualTo("high");

        var invalid = (OpenAiChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), "extreme");
        assertThat(invalid.getReasoningEffort()).isNull();
    }

    @Test
    void operationsKeepModelDefaultEffortAndUseTheSameDeadlineAcrossCompatibleEndpoints() {
        ChatModel model = mock(ChatModel.class);
        var openAi = OpenAiChatOptions.builder().model("deepseek-v4-pro");
        when(model.getDefaultOptions()).thenReturn(openAi.baseUrl("https://api.deepseek.com/v1").build());
        var automatic = (OpenAiChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), null, true);
        assertThat(automatic.getReasoningEffort()).isNull();
        assertThat(automatic.getTimeout()).isEqualTo(java.time.Duration.ofMinutes(6));
        assertThat(((OpenAiChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), "high", true)).getReasoningEffort())
                .isEqualTo("high");
        assertThat(((OpenAiChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), null)).getReasoningEffort())
                .isNull();
        when(model.getDefaultOptions()).thenReturn(openAi.baseUrl("https://api.deepseek.com.example/v1").build());
        var other = (OpenAiChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), null, true);
        assertThat(other.getReasoningEffort()).isNull();
        assertThat(other.getTimeout()).isEqualTo(automatic.getTimeout());
        assertThat(ChatModelFactory.replaysOpenAiToolReasoning(other)).isFalse();
    }

    @Test
    void appliesEffortToAnthropicOptions() {
        ChatModel model = mock(ChatModel.class);
        when(model.getDefaultOptions()).thenReturn(AnthropicChatOptions.builder().model("claude-sonnet-4-20250514").build());

        var low = (AnthropicChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), "LOW");
        assertThat(low.getOutputConfig()).isNotNull();
        assertThat(low.getOutputConfig().effort()).isPresent();
        assertThat(low.getOutputConfig().effort().get().asString()).isEqualTo("low");
        var automatic = (AnthropicChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), null, true);
        assertThat(automatic.getOutputConfig()).isNull();
        assertThat(automatic.getTimeout()).isEqualTo(java.time.Duration.ofMinutes(6));
    }
}
