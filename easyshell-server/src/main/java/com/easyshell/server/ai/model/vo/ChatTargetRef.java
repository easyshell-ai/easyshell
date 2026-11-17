package com.easyshell.server.ai.model.vo;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;

/** Server-captured historical labels and identities. Never execution authority. */
public record ChatTargetRef(String type, String id, String name, Long generation,
                            String sourceClusterId, String sourceClusterName, Long membershipRevision) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public ChatTargetRef {
        if ((!"HOST".equals(type) && !"CLUSTER".equals(type)) || id == null || id.isBlank()
                || ("HOST".equals(type) && (generation == null || generation <= 0))
                || ("CLUSTER".equals(type) && generation != null && generation != 0)
                || (membershipRevision != null && membershipRevision <= 0)
                || (sourceClusterId == null && sourceClusterName != null)) {
            throw new IllegalArgumentException("Invalid captured target reference");
        }
    }

    public static String writeServerColumn(List<ChatTargetRef> refs) {
        if (refs == null) return null;
        List<ChatTargetRef> snapshot = List.copyOf(refs);
        try {
            return JSON.writeValueAsString(snapshot);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot serialize captured refs", e);
        }
    }

    public static List<ChatTargetRef> readServerColumn(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return List.copyOf(JSON.readValue(json, new TypeReference<List<ChatTargetRef>>() {}));
        } catch (Exception invalidHistory) {
            // Preserve readable history without inventing references for old or invalid records.
            return null;
        }
    }
}
