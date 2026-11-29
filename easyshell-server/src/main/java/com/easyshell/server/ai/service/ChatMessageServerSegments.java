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
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<AiChatSegmentVO>> SEGMENT_LIST = new TypeReference<>() {};

    private ChatMessageServerSegments() {}

    /** Encodes ordered segments only when at least one tool segment is present. */
    public static String encodeProcessData(List<AiChatSegmentVO> segments) {
        if (segments == null || segments.isEmpty()) return null;
        boolean hasTool = segments.stream().anyMatch(segment -> segment != null && "tool".equals(segment.getKind()));
        if (!hasTool) return null;
        try {
            ObjectNode root = JSON.createObjectNode();
            root.set(FIELD, JSON.valueToTree(segments));
            return JSON.writeValueAsString(root);
        } catch (Exception ignored) {
            return null;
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
            boolean hasTool = segments.stream().anyMatch(segment -> segment != null && "tool".equals(segment.getKind()));
            return hasTool ? List.copyOf(segments) : List.of();
        } catch (Exception ignored) {
            return List.of();
        }
    }

    /**
     * Merges client-supplied process_data while strictly preserving any existing serverSegments
     * and stripping any client-attempted serverSegments field.
     */
    public static String mergeClientProcessData(String existingProcessData, String clientProcessData) {
        JsonNode preserved = extractRawNode(existingProcessData);
        if (clientProcessData == null || clientProcessData.isBlank()) {
            return preserved == null ? clientProcessData : existingProcessData;
        }
        try {
            JsonNode parsed = JSON.readTree(clientProcessData);
            if (!(parsed instanceof ObjectNode object)) {
                return preserved == null ? clientProcessData : existingProcessData;
            }
            object.remove(FIELD);
            if (preserved != null) {
                object.set(FIELD, preserved);
            }
            return JSON.writeValueAsString(object);
        } catch (Exception ignored) {
            return preserved == null ? clientProcessData : existingProcessData;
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
