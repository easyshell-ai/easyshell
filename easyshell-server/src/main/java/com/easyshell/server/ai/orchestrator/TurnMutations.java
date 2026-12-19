package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.capability.ToolSnapshot;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;

/** One execution loop, including all its iterations and steers. An unresolved write cannot open a new wait. */
final class TurnMutations {
    private boolean verificationOnly;

    boolean permits(ToolSnapshot snapshot, AssistantMessage.ToolCall call, ToolCallback callback) {
        if (!verificationOnly) return true;
        return !(callback instanceof McpChatTools.Lookup) && !"askUser".equals(call.name())
                && !ShellInvocationService.isShellTool(call.name()) && snapshot.isRead(call.name(), call.arguments());
    }

    ToolOutcome observe(ToolSnapshot snapshot, AssistantMessage.ToolCall call, String invocationId,
                        ServerToolInvocation.Captured<String> result) {
        var outcome = result.outcome();
        if (outcome != null && !outcome.matches(invocationId, call.name())) {
            throw new IllegalStateException("Mismatched invocation outcome");
        }
        if (outcome == null && (result.failure() != null || result.admitted())) {
            boolean read = !result.admitted() && snapshot.isRead(call.name(), call.arguments());
            outcome = read ? new ToolOutcome(invocationId, call.name(), ToolOutcome.Status.FAILED, "TOOL_READ_FAILED")
                    : new ToolOutcome(invocationId, call.name(), ToolOutcome.Status.UNKNOWN, "OUTCOME_UNKNOWN");
        }
        if (outcome != null && outcome.status() == ToolOutcome.Status.UNKNOWN
                && (result.admitted() || !snapshot.isRead(call.name(), call.arguments()))) {
            verificationOnly = true;
        }
        return outcome;
    }
}
