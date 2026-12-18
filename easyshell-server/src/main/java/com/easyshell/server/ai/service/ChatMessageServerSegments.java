package com.easyshell.server.ai.service;

import com.easyshell.server.ai.action.BusinessFormTools;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.AgentEvent;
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
    private static final List<String> TRACE_FIELDS = List.of("type", "kind", "agent", "toolName", "toolCallId",
            "callId", "toolArgs", "toolResult", "approvalTaskId", "questionId", "partStatus", "replyTextOffset",
            FIELD, DISPLAY_ONLY);

    private ChatMessageServerSegments() {}

    /** Source bodies are authorized through the evidence API, never through a shared run or trace. */
    public static boolean evidenceTool(String name) {
        return "searchSiteRecords".equals(name) || "readSiteRecord".equals(name)
                || "searchKnowledge".equals(name) || "readKnowledgeBlock".equals(name);
    }

    /** Old repair reads included grants, and even a failed reuse call can contain the grant ID. */
    public static boolean protectedTool(String name) {
        return evidenceTool(name) || "findCapabilities".equals(name) || "toolCatalog".equals(name)
                || "manageTools".equals(name) || "getTaskResult".equals(name) || "startSecurityInvestigation".equals(name)
                || BusinessFormTools.isForm(name)
                || "pinExperience".equals(name) || "reuseOpsRepair".equals(name)
                || "listProjectKnowledge".equals(name) || "loadDocumentSkill".equals(name)
                || "notebook".equals(name) || "sessionTodos".equals(name) || "utilities".equals(name)
                || "findFiles".equals(name) || "readFile".equals(name)
                || "listOpsRepairExperience".equals(name) || "getOpsRepairStatus".equals(name);
    }

    public static boolean privatePayload(String name, String value) {
        if (protectedTool(name)) return true;
        // Historical audit previews can include the grant in the resource ID or dispatch evidence.
        return "queryAuditLogs".equals(name) && value != null && (value.contains("ai_ops_authorization")
                || value.contains("AI_OPS_REPAIR_REVOKE") || value.contains("authority=AI_OPS_REUSE")
                || value.contains("decision=ALWAYS"));
    }

    public static String displayArgs(String name, String args) {
        return args != null && privatePayload(name, args) ? "{}" : args;
    }

    public static String displayResult(String name, String result) {
        return result != null && privatePayload(name, result) ? placeholder(name) : result;
    }

    private static String placeholder(String name) {
        return evidenceTool(name) ? "{\"type\":\"EVIDENCE\"}" : "{\"type\":\"REDACTED\"}";
    }

    static void protectEvidence(AgentEvent event) {
        String name = event.getToolName();
        if (!protectedTool(name)) return;
        if (event.getToolArgs() != null) event.setToolArgs("{}");
        if (event.getToolResult() != null) event.setToolResult(placeholder(name));
        event.setContent(null);
    }

    /** Scrub decoded JSON too: legacy client calls, sealed steer segments and recovery projections
     * can each contain a complete, independent copy of a tool payload. */
    static void protectTrace(JsonNode node) {
        if (node == null || !node.isContainerNode()) return;
        if (node instanceof ObjectNode object && object.hasNonNull("toolName")) {
            String name = object.path("toolName").asText();
            if (privatePayload(name, "queryAuditLogs".equals(name) ? object.toString() : null)) {
                object.retain(TRACE_FIELDS);
                if (object.hasNonNull("toolArgs")) object.put("toolArgs", "{}");
                if (object.hasNonNull("toolResult")) object.put("toolResult", placeholder(name));
            }
        }
        node.forEach(ChatMessageServerSegments::protectTrace);
    }

    /** The raw processData string is returned alongside the typed segments in history responses. */
    public static String displayProcessData(String toolName, String processData) {
        if (privatePayload(toolName, processData)) return null;
        return displayProcessData(processData);
    }

    private static String displayProcessData(String processData) {
        if (processData == null || processData.isBlank()) return processData;
        // Preserve non-trace metadata and legacy labels verbatim. Escaped field names need parsing.
        if (!processData.contains("tool") && !processData.contains(FIELD) && !processData.contains("\\u")) {
            return processData;
        }
        try {
            JsonNode root = JSON.readTree(processData);
            if (root == null || !root.isContainerNode()) return null;
            protectTrace(root);
            return JSON.writeValueAsString(root);
        } catch (Exception invalid) {
            return null; // Never echo a malformed or truncated trace.
        }
    }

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
            protectTrace(node);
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
            return protectedData ? displayProcessData(existingProcessData) : clientProcessData;
        }
        try {
            JsonNode parsed = JSON.readTree(clientProcessData);
            if (!(parsed instanceof ObjectNode object)) {
                return displayProcessData(protectedData ? existingProcessData : clientProcessData);
            }
            object.remove(FIELD);
            object.remove(DISPLAY_ONLY);
            if (displayOnly) object.put(DISPLAY_ONLY, true);
            if (preserved != null) {
                object.set(FIELD, preserved);
            }
            protectTrace(object);
            return JSON.writeValueAsString(object);
        } catch (Exception ignored) {
            return displayProcessData(protectedData ? existingProcessData : clientProcessData);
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
