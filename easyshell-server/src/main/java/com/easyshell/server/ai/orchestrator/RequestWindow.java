package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.ModelCapabilities;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

/** Local estimate for one assembled request. No transcript edits or provider calls. */
public record RequestWindow(long messages, long definitions, long media, long output, int window) {
    private static final int FRAMING = 4;
    // Image input and rendered document pages have provider-specific tokenization.
    private static final int MEDIA_RESERVE = 1024;

    static RequestWindow measure(Prompt prompt, int schemaBytes, int toolCount,
                                 ModelCapabilities limits, AgenticConfigService config) {
        limits.requireSupportedMedia(prompt.getInstructions());
        if (limits.contextWindow() == null || limits.contextWindow() <= 0) return null;
        return estimate(prompt, schemaBytes, toolCount, limits, config);
    }

    public static boolean fitsText(Prompt prompt, ModelCapabilities limits, AgenticConfigService config) {
        return limits.contextWindow() == null || limits.contextWindow() <= 0
                || estimate(prompt, 0, 0, limits, config).fits();
    }

    public long input() {
        return messages + definitions + media;
    }

    boolean fits() {
        return input() + output <= window;
    }

    private static RequestWindow estimate(Prompt prompt, int schemaBytes, int toolCount,
                                          ModelCapabilities limits, AgenticConfigService config) {
        int window = limits.contextWindow();
        double chars = TokenEstimator.charsPerToken(config);
        long messages = 0;
        long media = 0;
        for (var message : prompt.getInstructions()) {
            messages += FRAMING;
            if (message instanceof ToolResponseMessage results) {
                for (var result : results.getResponses()) {
                    messages += FRAMING + tokens(result.id(), chars) + tokens(result.name(), chars)
                            + tokens(result.responseData(), chars);
                }
                continue;
            }
            messages += tokens(message.getText(), chars);
            if (message instanceof AssistantMessage assistant) {
                for (var call : assistant.getToolCalls()) {
                    messages += FRAMING + tokens(call.id(), chars) + tokens(call.name(), chars)
                            + tokens(call.arguments(), chars);
                }
                for (var part : assistant.getReasoning()) messages += tokens(part.text(), chars);
            } else if (message instanceof UserMessage user) {
                media += (long) MEDIA_RESERVE * user.getMedia().size();
            }
        }
        long definitions = (long) Math.ceil(schemaBytes / chars) + (long) FRAMING * toolCount;
        var options = prompt.getOptions();
        Integer configured = options instanceof OpenAiChatOptions open && open.getMaxCompletionTokens() != null
                ? open.getMaxCompletionTokens() : options == null ? null : options.getMaxTokens();
        long output;
        if (configured != null && configured > 0) {
            output = configured;
        } else {
            double reserve = config.getDouble("ai.context.response-reserve-ratio", 0.3);
            if (!(reserve > 0 && reserve < 1)) reserve = 0.3;
            output = (long) Math.ceil(window * reserve);
            if (limits.maxOutputTokens() != null) output = Math.min(output, limits.maxOutputTokens());
        }
        return new RequestWindow(messages, definitions, media, output, window);
    }

    private static long tokens(String value, double chars) {
        return value == null ? 0 : (long) Math.ceil(value.length() / chars);
    }

    static final class Exceeded extends RuntimeException {}
}
