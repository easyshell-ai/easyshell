package com.easyshell.server.ai.context;

import java.util.Objects;

/** Capability ceiling, independent of agent identity and orchestration plan confirmation. */
public enum ChatExecutionMode {
    PLAN,
    BUILD;

    /** A delegate can narrow the parent's ceiling, but cannot widen it. */
    public ChatExecutionMode inherit(ChatExecutionMode requestedChildMode) {
        Objects.requireNonNull(requestedChildMode, "Explicit child execution mode required");
        return this == PLAN || requestedChildMode == PLAN ? PLAN : BUILD;
    }

    /** Classification must come from server-owned callback registration, never model arguments. */
    public boolean permits(ToolEffect effect) {
        if (effect == null || effect == ToolEffect.UNCLASSIFIED) return false;
        return this == BUILD || effect == ToolEffect.READ || effect == ToolEffect.DELEGATE;
    }

    public enum ToolEffect {
        READ,
        /** Permitted only when the child inherits this same capability ceiling. */
        DELEGATE,
        MUTATE,
        DISPATCH,
        CONSUME_CONFIRMATION,
        UNCLASSIFIED
    }
}
