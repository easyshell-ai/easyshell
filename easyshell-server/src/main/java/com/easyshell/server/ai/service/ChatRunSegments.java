package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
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

    /** Old persisted segments did not copy the question link from the run. Match exact call ids. */
    public static void attachQuestionLinks(AiChatRuns.Snapshot run, List<AiChatSegmentVO> segments) {
        Map<String, String> questionsByCall = new LinkedHashMap<>();
        for (JsonNode event : run.presentationEvents()) {
            String waitKind = event.path("waitKind").asText();
            if (!"AWAITING_INPUT".equals(event.path("type").asText())
                    || !("QUESTION".equals(waitKind) || "REPEATED_CALL".equals(waitKind))) continue;
            String callId = textOrNull(event, "callId");
            String questionId = textOrNull(event, "waitRef");
            if (callId != null && questionId != null) questionsByCall.put(callId, questionId);
        }
        for (AiChatSegmentVO segment : segments) {
            if (segment.getQuestionId() == null) segment.setQuestionId(questionsByCall.get(segment.getToolCallId()));
        }
    }

    public static List<AiChatSegmentVO> build(AiChatRuns.Snapshot run) {
        // A partial event ring or truncated content cannot reproduce the turn faithfully.
        if (run == null || run.contentTruncated() || run.oldestSequence() > 1) return List.of();
        List<AiChatSegmentVO> segments = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        Map<String, AiChatSegmentVO> pendingByCallId = new LinkedHashMap<>();
        List<AiChatSegmentVO> pendingWithoutId = new ArrayList<>();
        for (AiChatRuns.Event entry : run.events()) {
            if (entry == null || entry.sequence() <= 0 || entry.event() == null) continue;
            JsonNode event = entry.event();
            switch (event.path("type").asText()) {
                case "CONTENT", "PLAN_SUMMARY" -> text.append(event.path("content").asText(""));
                case "FACTS" -> {
                    var segment = ChatMessageServerSegments.factSegment(event);
                    if (segment == null) continue;
                    flushText(segments, text);
                    segments.add(segment);
                }
                case "TOOL_CALL" -> {
                    flushText(segments, text);
                    String callId = textOrNull(event, "callId");
                    AiChatSegmentVO segment = AiChatSegmentVO.builder()
                            .kind("tool")
                            .toolCallId(callId)
                            .toolName(event.path("toolName").asText(""))
                            .toolArgs(event.path("toolArgs").asText(""))
                            .partStatus("RUNNING")
                            .build();
                    segments.add(segment);
                    if (callId != null) pendingByCallId.put(callId, segment);
                    else pendingWithoutId.add(segment);
                }
                case "TOOL_RESULT" -> {
                    String callId = textOrNull(event, "callId");
                    AiChatSegmentVO segment = callId == null ? null : pendingByCallId.get(callId);
                    String name = textOrNull(event, "toolName");
                    if (segment != null && name != null && !name.equals(segment.getToolName())) continue;
                    if (segment != null) pendingByCallId.remove(callId);
                    if (segment == null && callId == null) {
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
                    if (segment != null) {
                        String toolResult = textOrNull(event, "toolResult");
                        segment.setToolOutcome(ToolOutcome.restore(event.get("toolOutcome"), callId, name));
                        segment.setToolResult(toolResult);
                        segment.setPartStatus("COMPLETED");
                        if (segment.getToolOutcome() == null && segment.getApprovalTaskId() == null && isRiskApprovalTool(segment.getToolName())) {
                            String confirmationTaskId = extractApprovalTaskId(toolResult);
                            if (confirmationTaskId != null) segment.setApprovalTaskId(confirmationTaskId);
                        }
                    }
                }
                case "AWAITING_INPUT" -> {
                    String id = textOrNull(event, "callId");
                    var pending = pendingByCallId.get(id);
                    var outcome = ToolOutcome.restore(event.get("toolOutcome"), id, textOrNull(event, "toolName"));
                    if (pending != null && outcome != null && outcome.status() == ToolOutcome.Status.WAITING
                            && outcome.matches(id, pending.getToolName()) && textOrNull(event, "waitRef") != null
                            && outcome.code().equals(textOrNull(event, "waitKind"))) pending.setToolOutcome(outcome);
                    if ("RISK_CONFIRMATION".equals(event.path("waitKind").asText())) {
                        String waitRef = textOrNull(event, "waitRef");
                        String callId = textOrNull(event, "callId");
                        if (waitRef != null) {
                            AiChatSegmentVO segment = callId == null ? null : pendingByCallId.get(callId);
                            if (segment == null && callId == null) {
                                for (int index = segments.size() - 1; index >= 0; index--) {
                                    AiChatSegmentVO candidate = segments.get(index);
                                    if ("tool".equals(candidate.getKind())
                                            && isRiskApprovalTool(candidate.getToolName())
                                            && candidate.getApprovalTaskId() == null) {
                                        segment = candidate;
                                        break;
                                    }
                                }
                            }
                            if (segment != null) {
                                segment.setApprovalTaskId(waitRef);
                                if (segment.getToolResult() == null) segment.setPartStatus("WAITING_APPROVAL");
                            }
                        }
                    }
                }
                case "STEER_ADMITTED" -> {
                    segments.clear();
                    text.setLength(0);
                    pendingByCallId.clear();
                    pendingWithoutId.clear();
                }
                default -> { }
            }
        }
        flushText(segments, text);
        attachQuestionLinks(run, segments);
        for (AiChatSegmentVO segment : segments) {
            if ("CANCELLED".equals(run.status()) && "RUNNING".equals(segment.getPartStatus())
                    && segment.getQuestionId() == null) segment.setPartStatus("CANCELLED");
        }
        return segments.stream().anyMatch(AiChatSegmentVO::requiresStorage) ? List.copyOf(segments) : List.of();
    }

    public static boolean isRiskApprovalTool(String toolName) {
        return ShellInvocationService.isShellTool(toolName);
    }

    public static String extractApprovalTaskId(String toolResult) {
        return ChatApprovalReceipt.taskId(toolResult);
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
