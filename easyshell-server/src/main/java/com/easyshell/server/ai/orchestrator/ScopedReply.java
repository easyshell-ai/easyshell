package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.List;

/** A resource answer can span chunks and tool rounds. Only its masked projection may leave the loop. */
final class ScopedReply {
    private final SensitiveDataFilter filter;
    private final StringBuilder pending = new StringBuilder();
    private String masked = "";

    ScopedReply(SensitiveDataFilter filter) {
        this.filter = filter;
    }

    /** Return the new part for model replay. A changed prefix cannot be safely split at the old boundary. */
    String append(String text) {
        if (text.isEmpty()) return "";
        String previous = masked;
        masked = filter.filter(pending.append(text).toString());
        return masked.startsWith(previous) ? masked.substring(previous.length()) : "";
    }

    String finish() {
        String answer = masked;
        pending.setLength(0);
        masked = "";
        return answer;
    }

    /** Keep protocol IDs and the original dispatch inputs separate from replay and display. */
    AssistantMessage.ToolCall project(AssistantMessage.ToolCall call) {
        String arguments = filter.filter(call.arguments());
        return new AssistantMessage.ToolCall(call.id(), call.type(), call.name(),
                "***".equals(arguments) ? "{}" : arguments);
    }

    List<ToolResponseMessage.ToolResponse> results(List<ToolResponseMessage.ToolResponse> results) {
        return results.stream().map(result -> new ToolResponseMessage.ToolResponse(
                result.id(), result.name(), filter.filter(result.responseData()))).toList();
    }
}
