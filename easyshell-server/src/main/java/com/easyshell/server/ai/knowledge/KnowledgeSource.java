package com.easyshell.server.ai.knowledge;

import java.util.List;
import java.util.Map;

/** A source owns its reference namespace, visibility checks and revision validation. */
public interface KnowledgeSource {
    String kind();

    List<Map<String, Object>> search(Long actor, String query, int limit, String connectorId);

    Map<String, Object> read(Long actor, String blockRef, String direction, String cursor, String connectorId);

    /** Local revision check only. A model retry must never cause another provider request. */
    default boolean permitsReuse(Long actor, String blockRef, String connectorId) {
        return false;
    }
}
