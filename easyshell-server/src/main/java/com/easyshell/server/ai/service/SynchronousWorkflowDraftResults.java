package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult;
import com.easyshell.server.ai.tool.WorkflowDraftTool;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** One synchronous request's results; invocation IDs are server allocated, not provider call IDs. */
final class SynchronousWorkflowDraftResults {
    private final List<TrustedWorkflowDraftResult> results = new ArrayList<>();

    ToolCallback[] wrap(ToolCallback[] callbacks) {
        if (Arrays.stream(callbacks).anyMatch(callback -> !WorkflowDraftTool.isTrustedCallback(callback))) {
            throw new IllegalArgumentException("Only trusted workflow draft callbacks may be collected");
        }
        return Arrays.stream(callbacks).map(CollectingCallback::new).toArray(ToolCallback[]::new);
    }

    synchronized List<TrustedWorkflowDraftResult> results() {
        return List.copyOf(results);
    }

    private final class CollectingCallback implements ToolCallback {
        private final ToolCallback trusted;

        private CollectingCallback(ToolCallback trusted) { this.trusted = trusted; }

        @Override public ToolDefinition getToolDefinition() { return trusted.getToolDefinition(); }
        @Override public ToolMetadata getToolMetadata() { return trusted.getToolMetadata(); }
        @Override public String call(String input) { return collect(() -> trusted.call(input)); }
        @Override public String call(String input, ToolContext context) {
            return collect(() -> trusted.call(input, context));
        }

        private String collect(Supplier<String> invocation) {
            String invocationId = "sync-" + UUID.randomUUID();
            String fullResult = invocation.get();
            TrustedWorkflowDraftResult projection = TrustedWorkflowDraftResult.fromInvocation(
                    trusted, fullResult, invocationId);
            synchronized (SynchronousWorkflowDraftResults.this) {
                if (projection != null && results.size() < TrustedWorkflowDraftResult.MAX_RESULTS) {
                    results.add(projection);
                }
            }
            return fullResult;
        }
    }
}
