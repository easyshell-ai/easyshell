package com.easyshell.server.ai.service;

import com.easyshell.server.ai.action.BusinessFormTools;
import com.easyshell.server.ai.agent.AgentDefinitionCatalog;
import com.easyshell.server.ai.channel.NotificationDeliveries;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Server-owned ordered segment metadata stored on {@code ai_chat_message.process_data}.
 * Survives bounded run-event ring truncation and multi-steer assistant splits while preventing
 * client {@code /process-data} writes from forging or erasing server-recorded segments.
 */
public final class ChatMessageServerSegments {
    static final String FIELD = "serverSegments";
    private static final String DISPLAY_ONLY = "serverDisplayOnly";
    private static final String DELEGATE = "delegateTask";
    private static final String NOTIFY = "sendNotification";
    private static final Set<String> NOTIFICATION_STATUSES = Set.of("REJECTED", "NOT_EXECUTED", "NOT_BOUND",
            "MODE_REQUIRED", "SCOPE_REQUIRED", "INVALID_TOOL_BATCH", "OUTCOME_UNKNOWN");
    private static final Set<String> NOTIFICATION_CODES = Set.of("NOTIFICATION_DENIED", "NOTIFICATION_INVALID_CHANNEL",
            "NOTIFICATION_INVALID_MESSAGE", "NOTIFICATION_INVALID_TYPE", "NOTIFICATION_INVALID_REQUEST",
            "NOTIFICATION_DESTINATION_UNAVAILABLE", "NOTIFICATION_DESTINATION_CHANGED", "NOTIFICATION_MESSAGE_CHANGED",
            "NOTIFICATION_DELIVERY_UNCERTAIN", "NOTIFICATION_STATE_CHANGED", "NOTIFICATION_RECEIPT_UNAVAILABLE",
            "NOTIFICATION_NOT_FOUND", "NOTIFICATION_KEY_CONFLICT", "NOTIFICATION_KEY_INVALID");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectReader RECEIPT = JSON.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern RECEIPT_CODE = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final TypeReference<List<AiChatSegmentVO>> SEGMENT_LIST = new TypeReference<>() {};
    private static final List<String> TRACE_FIELDS = List.of("type", "kind", "agent", "toolName", "toolCallId",
            "callId", "toolArgs", "toolResult", "approvalTaskId", "questionId", "partStatus", "replyTextOffset",
            FIELD, DISPLAY_ONLY, "delegationStatus", "toolOutcome", "waitKind", "waitRef");

    private ChatMessageServerSegments() {}

    /** Source bodies are authorized through the evidence API, never through a shared run or trace. */
    public static boolean evidenceTool(String name) {
        return "searchSiteRecords".equals(name) || "readSiteRecord".equals(name)
                || "searchKnowledge".equals(name) || "readKnowledgeBlock".equals(name);
    }

    /** Even failed calls can contain private material such as delegation prompts and repair grants. */
    public static boolean protectedTool(String name) {
        return evidenceTool(name) || "findCapabilities".equals(name) || "toolCatalog".equals(name)
                || "manageTools".equals(name) || DELEGATE.equals(name) || "getTaskResult".equals(name)
                || "startSecurityInvestigation".equals(name) || NOTIFY.equals(name)
                || BusinessFormTools.isForm(name)
                || "pinExperience".equals(name) || "reuseOpsRepair".equals(name)
                || "listProjectKnowledge".equals(name) || "loadDocumentSkill".equals(name)
                || SkillScriptTools.NAME.equals(name)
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
        String visible = traceResult(name, result);
        return result != null && visible == null ? placeholder(name) : visible;
    }

    /** Iteration history omits private results; ordered segments also need a completion marker. */
    public static String traceResult(String name, String result) {
        if (result == null || !privatePayload(name, result)) return result;
        if (!DELEGATE.equals(name) && !NOTIFY.equals(name)) return null;
        if (NOTIFY.equals(name) && NOTIFICATION_CODES.contains(result)) return result;
        // Legacy receipts can echo private arguments or an entire child response.
        try {
            JsonNode parsed = RECEIPT.readTree(result);
            if (parsed == null) return null;
            if (NOTIFY.equals(name)) return notificationReceipt(parsed);
            if (!(parsed instanceof ObjectNode source)) return null;
            var receipt = JSON.createObjectNode();
            for (var entry : source.properties()) {
                var value = entry.getValue();
                boolean visible = switch (entry.getKey()) {
                    case "childSessionId", "runId" -> value.isTextual();
                    case "status", "reason", "requiredMode" -> value.isTextual() && RECEIPT_CODE.matcher(value.textValue()).matches();
                    case "executed", "retryable" -> value.isBoolean();
                    case "slots" -> value.isArray() && value.valueStream().allMatch(slot ->
                            slot.isTextual() && AgentDefinitionCatalog.KEYS.contains(slot.textValue()));
                    default -> false;
                };
                if (visible) receipt.set(entry.getKey(), value);
            }
            return receipt.isEmpty() ? null : receipt.toString();
        } catch (JsonProcessingException malformed) {
            return null;
        }
    }

    private static String notificationReceipt(JsonNode source) {
        // Spring AI quotes non-JSON string results. Never publish free-form errors or legacy previews.
        if (source.isTextual() && NOTIFICATION_CODES.contains(source.textValue())) return source.textValue();
        if (!(source instanceof ObjectNode object)) return null;
        if (!object.has("channels")) {
            if (!NOTIFICATION_STATUSES.contains(object.path("status").asText(""))) return null;
            object.retain("status", "executed", "retryable");
            if (!object.path("executed").isBoolean()) object.remove("executed");
            if (!object.path("retryable").isBoolean()) object.remove("retryable");
            return object.toString();
        }
        var channels = object.path("channels");
        if (!channels.isArray() || channels.size() != 1 || !(channels.get(0) instanceof ObjectNode channel)
                || !NotificationDeliveries.CHANNELS.contains(channel.path("channel").asText(""))
                || !channel.path("partial").isBoolean() || !(channel.path("targets") instanceof ObjectNode targets)) {
            return null;
        }
        try {
            PushOutcome.valueOf(channel.path("outcome").asText(""));
            // The router assigns consecutive ordinals; an arbitrary key could be a real destination.
            for (int i = 1; i <= targets.size(); i++) {
                PushOutcome.valueOf(targets.path("target-" + i).asText(""));
            }
        } catch (IllegalArgumentException invalidOutcome) {
            return null;
        }
        channel.retain("channel", "outcome", "partial", "targets");
        return object.retain("channels").toString();
    }

    private static String placeholder(String name) {
        return evidenceTool(name) ? "{\"type\":\"EVIDENCE\"}" : "{\"type\":\"REDACTED\"}";
    }

    static void protectEvidence(AgentEvent event) {
        String name = event.getToolName();
        if (!protectedTool(name)) return;
        // Freeze the same public projection for downstream sinks that retain the raw event.
        event.setToolArgs(event.getToolArgs());
        event.setToolResult(event.getToolResult());
        event.setContent(null);
    }

    /** Scrub decoded JSON too: legacy client calls, sealed steer segments and recovery projections
     * can each contain a complete, independent copy of a tool payload. */
    static void protectTrace(JsonNode node) {
        if (node == null || !node.isContainerNode()) return;
        if (node instanceof ObjectNode object) {
            if (object.has("toolOutcome")) {
                var type = object.path("type").textValue();
                String id = "tool".equals(object.path("kind").textValue()) ? object.path("toolCallId").textValue()
                        : "TOOL_RESULT".equals(type) || "AWAITING_INPUT".equals(type) ? object.path("callId").textValue() : null;
                if (ToolOutcome.restore(object.get("toolOutcome"), id, object.path("toolName").textValue()) == null) {
                    object.remove("toolOutcome");
                }
            }
            String name = object.path("toolName").asText();
            if (object.hasNonNull("toolName") && privatePayload(name, "queryAuditLogs".equals(name) ? object.toString() : null)) {
                object.retain(TRACE_FIELDS);
                if (object.hasNonNull("toolArgs")) object.put("toolArgs", "{}");
                if (object.hasNonNull("toolResult")) {
                    JsonNode result = object.get("toolResult");
                    object.put("toolResult", DELEGATE.equals(name) || NOTIFY.equals(name)
                            ? displayResult(name, result.isTextual() ? result.textValue() : result.toString())
                            : placeholder(name));
                }
            }
            // The validated receipt contains the same tool name, but is not another display trace.
            for (var field : object.properties()) {
                if (!"toolOutcome".equals(field.getKey())) protectTrace(field.getValue());
            }
            return;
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
            JsonNode root = RECEIPT.readTree(processData);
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

    static String encodeDelegated(List<AiChatSegmentVO> segments, String status, SensitiveDataFilter filter) {
        ObjectNode root = JSON.createObjectNode().put("delegationStatus", status);
        if (segments.stream().anyMatch(AiChatSegmentVO::requiresStorage)) {
            if (segments.stream().anyMatch(segment -> segment.getFacts() != null)) root.put(DISPLAY_ONLY, true);
            root.set(FIELD, JSON.valueToTree(filter.filterJson(JSON.convertValue(segments, Object.class))));
        }
        return root.toString();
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
            JsonNode root = RECEIPT.readTree(processData);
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
        JsonNode existing = serverMetadata(existingProcessData);
        JsonNode preserved = existing == null ? null : existing.get(FIELD);
        JsonNode delegation = existing == null ? null : existing.get("delegationStatus");
        boolean displayOnly = displayOnly(existingProcessData);
        boolean protectedData = preserved != null || displayOnly || delegation != null;
        if (clientProcessData == null || clientProcessData.isBlank()) {
            return protectedData ? displayProcessData(existingProcessData) : clientProcessData;
        }
        try {
            JsonNode parsed = RECEIPT.readTree(clientProcessData);
            if (!(parsed instanceof ObjectNode object)) {
                return displayProcessData(existingProcessData);
            }
            stripClientClaims(object);
            if (displayOnly) object.put(DISPLAY_ONLY, true);
            if (delegation != null && delegation.isTextual()) object.set("delegationStatus", delegation);
            if (preserved != null && preserved.isArray() && !preserved.isEmpty()) object.set(FIELD, preserved);
            protectTrace(object);
            return JSON.writeValueAsString(object);
        } catch (Exception ignored) {
            return displayProcessData(existingProcessData);
        }
    }

    private static void stripClientClaims(JsonNode node) {
        if (!node.isContainerNode()) return;
        if (node instanceof ObjectNode object) {
            object.remove(FIELD);
            object.remove(DISPLAY_ONLY);
            object.remove("delegationStatus");
            object.remove("toolOutcome");
        }
        node.forEach(ChatMessageServerSegments::stripClientClaims);
    }

    private static JsonNode serverMetadata(String processData) {
        if (processData == null || processData.isBlank()) return null;
        try {
            return RECEIPT.readTree(processData);
        } catch (Exception ignored) {
            return null;
        }
    }
}
