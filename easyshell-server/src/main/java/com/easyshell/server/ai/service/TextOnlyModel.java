package com.easyshell.server.ai.service;

import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.util.CollectionUtils;

/** One tool-free call. The caller owns the text format and any publication checks. */
public final class TextOnlyModel {
    private TextOnlyModel() {}

    public static String call(ChatModel model, Prompt prompt) {
        // Providers may merge defaults back into explicit per-call options.
        requireToolFree(model.getDefaultOptions());
        requireToolFree(prompt.getOptions());
        var response = model.call(prompt);
        var results = response == null ? null : response.getResults();
        if (results == null || results.size() != 1) throw new InvalidResponseException();
        var result = results.get(0);
        if (result == null || result.getMetadata() == null) throw new InvalidResponseException();
        var finish = result.getMetadata().getFinishReasonCategory();
        if (finish != FinishReasonCategory.COMPLETED && finish != FinishReasonCategory.UNSPECIFIED) {
            throw new InvalidResponseException();
        }
        var output = result.getOutput();
        if (output == null || output.hasToolCalls() || !CollectionUtils.isEmpty(output.getMedia())) {
            throw new InvalidResponseException();
        }
        String text = output.getText();
        if (text == null || text.isBlank()) throw new InvalidResponseException();
        return text;
    }

    public static void requireToolFree(ChatOptions options) {
        if (options instanceof ToolCallingChatOptions tools && !CollectionUtils.isEmpty(tools.getToolCallbacks())) {
            throw new IllegalStateException("Text-only model has tool callbacks");
        }
        if (options instanceof OpenAiChatOptions openAi
                && (openAi.getToolChoice() != null || !CollectionUtils.isEmpty(openAi.getExtraBody()))) {
            throw new IllegalStateException("Text-only model has extra request options");
        }
        if (options instanceof AnthropicChatOptions anthropic
                && (anthropic.getToolChoice() != null || anthropic.getWebSearchTool() != null
                || anthropic.getSkillContainer() != null || !CollectionUtils.isEmpty(anthropic.getCitationDocuments()))) {
            throw new IllegalStateException("Text-only model has additional bindings");
        }
    }

    public static final class InvalidResponseException extends IllegalStateException {
        private InvalidResponseException() {
            super("Expected one complete text response");
        }
    }
}
