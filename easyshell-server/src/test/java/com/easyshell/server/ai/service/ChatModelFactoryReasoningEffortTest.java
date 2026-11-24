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
    void appliesEffortToAnthropicOptions() {
        ChatModel model = mock(ChatModel.class);
        when(model.getDefaultOptions()).thenReturn(AnthropicChatOptions.builder().model("claude-sonnet-4-20250514").build());

        var low = (AnthropicChatOptions) ChatModelFactory.toolChatOptions(model, List.of(), "LOW");
        assertThat(low.getOutputConfig()).isNotNull();
        assertThat(low.getOutputConfig().effort()).isPresent();
        assertThat(low.getOutputConfig().effort().get().asString()).isEqualTo("low");
    }
}
