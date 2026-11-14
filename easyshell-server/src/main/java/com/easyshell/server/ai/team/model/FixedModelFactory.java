package com.easyshell.server.ai.team.model;

import org.springframework.ai.chat.model.ChatModel;

/** Fresh per-request model, no mutable configuration defaults, cache or tool registration. */
@FunctionalInterface
public interface FixedModelFactory {
    ChatModel create(FixedModelConfiguration configuration);
}
