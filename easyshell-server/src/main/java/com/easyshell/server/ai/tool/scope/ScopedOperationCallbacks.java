package com.easyshell.server.ai.tool.scope;

import org.springframework.ai.tool.ToolCallback;

/** Implemented by the scoped operations factory. Never return global callbacks on scope failure. */
public interface ScopedOperationCallbacks {
    ToolCallback[] callbacks(AiToolContext context);

    default ToolCallback[] catalog(AiToolContext context) { return callbacks(context); }

    default String completedResult(AiToolContext context, String taskId) { return null; }
}
