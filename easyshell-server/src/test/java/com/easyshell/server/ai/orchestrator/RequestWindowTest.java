package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.ModelCapabilities;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RequestWindowTest {
    private final AgenticConfigService config = mock(AgenticConfigService.class);

    @Test void retryOrAdditionalDefinitionsCanCrossAnExactWindowWithoutChangingHistory() {
        var messages = List.of(new UserMessage("hello"));
        var options = OpenAiChatOptions.builder().maxCompletionTokens(12).build();
        var limits = new ModelCapabilities(null, 18, 100, null, null, null);
        var prompt = new Prompt(messages.get(0), options);
        assertThat(RequestWindow.measure(prompt, 0, 0, limits, config).fits()).isTrue();
        var retry = new Prompt(List.of(messages.get(0), new UserMessage("retry")), options);
        assertThat(RequestWindow.measure(retry, 0, 0, limits, config).fits()).isFalse();
        assertThat(RequestWindow.measure(prompt, 30, 1, limits, config).fits()).isFalse();
        assertThat(prompt.getInstructions()).containsExactly(messages.get(0));
        assertThat(RequestWindow.measure(prompt, 0, 0, ModelCapabilities.UNKNOWN, config)).isNull();
    }

    @Test void countsSystemMediaArgumentsAndToolResponseBodies() {
        var image = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(new ByteArrayResource(new byte[]{1})).build();
        var call = new AssistantMessage.ToolCall("c", "function", "readFile", "x".repeat(600));
        var response = new ToolResponseMessage.ToolResponse("c", "readFile", "r".repeat(900));
        var prompt = new Prompt(List.of(new SystemMessage("s".repeat(300)),
                UserMessage.builder().text("file").media(List.of(image)).build(),
                AssistantMessage.builder().content("").toolCalls(List.of(call)).build(),
                ToolResponseMessage.builder().responses(List.of(response)).build()));
        var limits = new ModelCapabilities(null, 1600, 50, true, null, null);
        var estimate = RequestWindow.measure(prompt, 0, 0, limits, config);
        assertThat(estimate.messages()).isGreaterThan(600);
        assertThat(estimate.media()).isPositive();
        assertThat(estimate.output()).isEqualTo(50);
        assertThat(estimate.fits()).isFalse();
    }
}
