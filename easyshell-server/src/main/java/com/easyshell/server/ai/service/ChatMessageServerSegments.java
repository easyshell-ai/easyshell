package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * Server-owned ordered segment metadata stored on {@code ai_chat_message.process_data}.
 * Survives bounded run-event ring truncation and multi-steer assistant splits while preventing
 * client {@code /process-data} writes from forging or erasing server-recorded segments.
 */
public final class ChatMessageServerSegments {
    static final String FIELD = "serverSegments";
    private static final String DISPLAY_ONLY = "serverDisplayOnly";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<AiChatSegmentVO>> SEGMENT_LIST = new TypeReference<>() {};

    private ChatMessageServerSegments() {}

    /** Plain text is already stored in the message body. */
    public static String encodeProcessData(List<AiChatSegmentVO> segments) {
        return encodeProcessData(segments, false);
    }

    /** Persist the model exclusion even on a text-only final segment after a steer. */
    static String encodeProcessData(List<AiChatSegmentVO> segments, boolean displayOnly) {
        boolean structured = segments != null && segments.stream().anyMatch(s -> s != null && s.requiresStorage());
        if (!structured && !displayOnly) return null;
        if (structured && segments.stream().anyMatch(s -> s != null && s.getFacts() != null)) displayOnly = true;
        try {
            ObjectNode root = JSON.createObjectNode();
            if (displayOnly) root.put(DISPLAY_ONLY, true);
            if (structured) root.set(FIELD, JSON.valueToTree(segments));
            return JSON.writeValueAsString(root);
        } catch (Exception ignored) {
            return displayOnly ? "{\"serverDisplayOnly\":true}" : null;
        }
    }

    public static boolean displayOnly(String processData) {
        if (processData == null || !processData.contains(DISPLAY_ONLY)) return false;
        try {
            return JSON.readTree(processData).path(DISPLAY_ONLY).asBoolean(false);
        } catch (Exception malformed) {
            return true;
        }
    }

    /** Reads server-persisted segments from process_data, returning empty for legacy/plain rows. */
    public static List<AiChatSegmentVO> readServerSegments(String processData) {
        if (processData == null || processData.isBlank() || !processData.contains(FIELD)) return List.of();
        try {
            JsonNode root = JSON.readTree(processData);
            JsonNode node = root == null ? null : root.get(FIELD);
            if (node == null || !node.isArray() || node.isEmpty()) return List.of();
            List<AiChatSegmentVO> segments = JSON.convertValue(node, SEGMENT_LIST);
            return segments.stream().anyMatch(AiChatSegmentVO::requiresStorage) ? List.copyOf(segments) : List.of();
        } catch (Exception ignored) {
            return List.of();
        }
    }

    static AiChatSegmentVO factSegment(JsonNode event) {
        try {
            var facts = JSON.convertValue(event.get("facts"), com.easyshell.server.ai.assistant.GuardedAnswer.Facts.class);
            return facts == null ? null : AiChatSegmentVO.builder().kind("facts").facts(facts).build();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /**
     * Neither ordered segments nor the model exclusion can be replaced by a client trace update.
     */
    public static String mergeClientProcessData(String existingProcessData, String clientProcessData) {
        JsonNode preserved = extractRawNode(existingProcessData);
        boolean displayOnly = displayOnly(existingProcessData);
        boolean protectedData = preserved != null || displayOnly;
        if (clientProcessData == null || clientProcessData.isBlank()) {
            return protectedData ? existingProcessData : clientProcessData;
        }
        try {
            JsonNode parsed = JSON.readTree(clientProcessData);
            if (!(parsed instanceof ObjectNode object)) {
                return protectedData ? existingProcessData : clientProcessData;
            }
            object.remove(FIELD);
            object.remove(DISPLAY_ONLY);
            if (displayOnly) object.put(DISPLAY_ONLY, true);
            if (preserved != null) {
                object.set(FIELD, preserved);
            }
            return JSON.writeValueAsString(object);
        } catch (Exception ignored) {
            return protectedData ? existingProcessData : clientProcessData;
        }
    }

    private static JsonNode extractRawNode(String processData) {
        if (processData == null || processData.isBlank() || !processData.contains(FIELD)) return null;
        try {
            JsonNode root = JSON.readTree(processData);
            JsonNode node = root == null ? null : root.get(FIELD);
            return node != null && node.isArray() && !node.isEmpty() ? node : null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
