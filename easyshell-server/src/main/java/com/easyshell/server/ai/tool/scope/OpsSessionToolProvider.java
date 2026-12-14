package com.easyshell.server.ai.tool.scope;

import org.springframework.ai.tool.ToolCallback;

/** Supplies only the operations tools allowed by the persisted session and its current scope. */
public interface OpsSessionToolProvider {
    ToolCallback[] operationsCallbacks(AiToolContext context);

    default String operationsInstructions(AiToolContext context) { return ""; }
}
