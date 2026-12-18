package com.easyshell.server.ai.catalog;

import com.easyshell.server.ai.model.entity.AiChatSession;

/**
 * The human-turn site reader publishes this metadata alongside its callback registration.
 * The catalog must never prepare a turn to discover a read capability: preparation can prefetch.
 */
@FunctionalInterface
public interface SharedReadRegistration {
    boolean reviewOnly(AiChatSession session);
}
