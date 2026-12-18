package com.easyshell.server.ai.tool.scope;

import org.springframework.ai.tool.ToolCallback;

import java.util.Optional;

/** Supplies only the operations tools allowed by the persisted session and its current scope. */
public interface OpsSessionToolProvider {
    ToolCallback[] operationsCallbacks(AiToolContext context);

    default ToolCallback[] catalog(AiToolContext context) { return operationsCallbacks(context); }

    default String operationsInstructions(AiToolContext context) { return ""; }

    /** Keep both factory origins intact; generic operations callbacks cannot supply a Shell. */
    record HostCallbacks(ToolCallback[] reads, ToolCallback[] operations) {}

    @FunctionalInterface
    interface IncidentHost {
        Optional<HostCallbacks> resolve(AiToolContext context);
    }
}
