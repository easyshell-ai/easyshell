package com.easyshell.server.ai;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

/** A complete synthetic provider reply, never an intermediate streaming fragment. */
public final class ModelReply {
    private ModelReply() {}

    public static ChatResponse completed(AssistantMessage message) {
        var metadata = ChatGenerationMetadata.builder().finishReason(message.hasToolCalls() ? "tool_calls" : "stop").build();
        return new ChatResponse(List.of(new Generation(message, metadata)));
    }
}
