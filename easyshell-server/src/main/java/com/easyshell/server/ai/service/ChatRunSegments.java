package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds the ordered transcript view from durable run events. */
public final class ChatRunSegments {

    private ChatRunSegments() {}

    public static Map<Long, List<AiChatSegmentVO>> byMessage(List<AiChatRuns.Snapshot> runs) {
        Map<Long, List<AiChatSegmentVO>> byMessage = new LinkedHashMap<>();
        if (runs == null) return byMessage;
        for (AiChatRuns.Snapshot run : runs) {
            if (run == null || run.assistantMessageId() == null) continue;
            List<AiChatSegmentVO> segments = build(run);
            if (!segments.isEmpty()) byMessage.put(run.assistantMessageId(), segments);
        }
        return byMessage;
    }

    public static List<AiChatSegmentVO> build(AiChatRuns.Snapshot run) {
        // A partial event ring or truncated content cannot reproduce the turn faithfully.
        if (run == null || run.contentTruncated() || run.oldestSequence() > 1) return List.of();
        List<AiChatSegmentVO> segments = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        Map<String, AiChatSegmentVO> pendingByCallId = new LinkedHashMap<>();
        List<AiChatSegmentVO> pendingWithoutId = new ArrayList<>();
        boolean hasTool = false;
        for (AiChatRuns.Event entry : run.events()) {
            if (entry == null || entry.sequence() <= 0 || entry.event() == null) continue;
            JsonNode event = entry.event();
            switch (event.path("type").asText()) {
                case "CONTENT", "PLAN_SUMMARY" -> text.append(event.path("content").asText(""));
                case "TOOL_CALL" -> {
                    flushText(segments, text);
                    String callId = textOrNull(event, "callId");
                    AiChatSegmentVO segment = AiChatSegmentVO.builder()
                            .kind("tool")
                            .toolCallId(callId)
                            .toolName(event.path("toolName").asText(""))
                            .toolArgs(event.path("toolArgs").asText(""))
                            .build();
                    segments.add(segment);
                    if (callId != null) pendingByCallId.put(callId, segment);
                    else pendingWithoutId.add(segment);
                    hasTool = true;
                }
                case "TOOL_RESULT" -> {
                    String callId = textOrNull(event, "callId");
                    AiChatSegmentVO segment = callId == null ? null : pendingByCallId.remove(callId);
                    if (segment == null) {
                        String toolName = event.path("toolName").asText("");
                        for (int index = pendingWithoutId.size() - 1; index >= 0; index--) {
                            AiChatSegmentVO candidate = pendingWithoutId.get(index);
                            if (candidate.getToolResult() == null && (toolName.isEmpty() || toolName.equals(candidate.getToolName()))) {
                                segment = candidate;
                                pendingWithoutId.remove(index);
                                break;
                            }
                        }
                    }
                    if (segment != null) segment.setToolResult(textOrNull(event, "toolResult"));
                }
                case "AWAITING_INPUT" -> {
                    if ("RISK_CONFIRMATION".equals(event.path("waitKind").asText())) {
                        String waitRef = textOrNull(event, "waitRef");
                        String callId = textOrNull(event, "callId");
                        if (waitRef != null && callId != null) {
                            AiChatSegmentVO segment = pendingByCallId.get(callId);
                            if (segment != null) segment.setApprovalTaskId(waitRef);
                        }
                    }
                }
                default -> { }
            }
        }
        flushText(segments, text);
        return hasTool ? List.copyOf(segments) : List.of();
    }

    private static void flushText(List<AiChatSegmentVO> segments, StringBuilder text) {
        if (text.isEmpty()) return;
        String value = text.toString();
        text.setLength(0);
        if (value.isBlank()) return;
        segments.add(AiChatSegmentVO.builder().kind("text").text(value).build());
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() && !value.textValue().isEmpty() ? value.textValue() : null;
    }
}
