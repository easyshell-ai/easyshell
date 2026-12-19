package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatRunSegmentsTest {
    private final ObjectMapper json = new ObjectMapper();

    private AiChatRuns.Event event(long sequence, String type, String field, String value) {
        ObjectNode node = json.createObjectNode().put("type", type);
        if (field != null) node.put(field, value);
        return new AiChatRuns.Event(sequence, node);
    }

    private AiChatRuns.Snapshot snapshot(long oldest, boolean truncated, List<AiChatRuns.Event> events) {
        return new AiChatRuns.Snapshot("run", "session", "COMPLETED", oldest, events.size(), "",
                truncated, events, "PERSISTENT", 42L);
    }

    @Test
    void onlyExactApplicationIdentityCanSettleThePendingCall() {
        var call = AgentEvent.toolCall("notebook", "{}", "assistant", "app");
        var mismatch = json.createObjectNode().put("type", "TOOL_RESULT").put("callId", "app")
                .put("toolName", "delegateTask").put("toolResult", "wrong");
        mismatch.set("toolOutcome", json.valueToTree(new ToolOutcome("app", "delegateTask", ToolOutcome.Status.ACCEPTED, "ADMITTED")));
        var result = AgentEvent.toolResult("notebook", "result", "assistant");
        result.setCallId("app");
        var outcome = new ToolOutcome("app", "notebook", ToolOutcome.Status.UNKNOWN, "OUTCOME_UNKNOWN");
        result.setToolOutcome(outcome);
        var exact = new AiChatRuns.Event(3, json.valueToTree(result));
        var events = List.of(new AiChatRuns.Event(1, json.valueToTree(call)), new AiChatRuns.Event(2, mismatch),
                exact, new AiChatRuns.Event(4, mismatch));
        assertThat(ChatRunSegments.build(snapshot(1, false, events))).singleElement()
                .satisfies(segment -> assertThat(segment.getToolOutcome()).isEqualTo(outcome));
        var forged = exact.event().deepCopy();
        ((ObjectNode) forged.get("toolOutcome")).put("invocationId", "provider");
        var damaged = List.of(events.get(0), new AiChatRuns.Event(2, forged));
        assertThat(ChatRunSegments.build(snapshot(1, false, damaged))).singleElement()
                .satisfies(segment -> assertThat(segment.getToolOutcome()).isNull());
    }

    @Test
    void aPublishedWaitHasTheSameTypedIdentityLiveAndInReplay() {
        var run = new OrchestrationRun();
        var id = run.newToolInvocationId();
        run.recordToolCall(id, "askUser", "{}");
        var call = AgentEvent.toolCall("askUser", "{}", "assistant", id);
        var wait = run.recordToolWait(id, "askUser", "QUESTION", "q");
        var events = List.of(new AiChatRuns.Event(1, json.valueToTree(call)), new AiChatRuns.Event(2, json.valueToTree(wait)));
        assertThat(wait.getToolOutcome().status()).isEqualTo(ToolOutcome.Status.WAITING);
        assertThat(ChatRunSegments.build(snapshot(1, false, events))).isEqualTo(run.snapshotSegment().segments());
    }

    @Test
    void keepsTextToolsAndDelegationInEventOrder() {
        List<AiChatRuns.Event> events = new ArrayList<>();
        events.add(event(1, "CONTENT", "content", "I will inspect. "));
        events.add(event(2, "TOOL_CALL", "toolName", "listHosts"));
        ((ObjectNode) events.get(1).event()).put("callId", "c1");
        events.add(event(3, "TOOL_RESULT", "toolResult", "host-a"));
        ((ObjectNode) events.get(2).event()).put("callId", "c1");
        events.add(event(4, "CONTENT", "content", "Now delegate. "));
        events.add(event(5, "TOOL_CALL", "toolName", "delegateTask"));
        ((ObjectNode) events.get(4).event()).put("callId", "c2");
        events.add(event(6, "TOOL_RESULT", "toolResult", "{\"childSessionId\":\"child\"}"));
        ((ObjectNode) events.get(5).event()).put("callId", "c2");
        events.add(event(7, "CONTENT", "content", "Done."));

        List<AiChatSegmentVO> segments = ChatRunSegments.build(snapshot(1, false, events));

        assertThat(segments).extracting(AiChatSegmentVO::getKind)
                .containsExactly("text", "tool", "text", "tool", "text");
        assertThat(segments).extracting(AiChatSegmentVO::getText)
                .containsExactly("I will inspect. ", null, "Now delegate. ", null, "Done.");
        assertThat(segments.get(1).getToolName()).isEqualTo("listHosts");
        assertThat(segments.get(1).getToolResult()).isEqualTo("host-a");
        assertThat(segments.get(1).getPartStatus()).isEqualTo("COMPLETED");
        assertThat(segments.get(3).getPartStatus()).isEqualTo("COMPLETED");
        assertThat(segments.get(3).getToolName()).isEqualTo("delegateTask");
        assertThat(segments.get(3).getToolResult()).contains("childSessionId");
    }

    @Test
    void matchesResultsWithoutCallIdsByToolName() {
        List<AiChatRuns.Event> events = new ArrayList<>();
        events.add(event(1, "CONTENT", "content", "Checking."));
        events.add(event(2, "TOOL_CALL", "toolName", "getHostMetrics"));
        events.add(event(3, "TOOL_RESULT", "toolResult", "cpu=1"));

        List<AiChatSegmentVO> segments = ChatRunSegments.build(snapshot(1, false, events));

        assertThat(segments).hasSize(2);
        assertThat(segments.get(1).getToolName()).isEqualTo("getHostMetrics");
        assertThat(segments.get(1).getToolResult()).isEqualTo("cpu=1");
    }

    @Test
    void refusesPartialOrTruncatedRunsAndPlainText() {
        List<AiChatRuns.Event> tools = List.of(
                event(1, "TOOL_CALL", "toolName", "listHosts"),
                event(2, "TOOL_RESULT", "toolResult", "ok"));

        assertThat(ChatRunSegments.build(snapshot(2, false, tools))).isEmpty();
        assertThat(ChatRunSegments.build(snapshot(1, true, tools))).isEmpty();
        assertThat(ChatRunSegments.build(snapshot(1, false,
                List.of(event(1, "CONTENT", "content", "only text"))))).isEmpty();
    }

    @Test
    void mapsSegmentsToTheBoundAssistantMessage() {
        List<AiChatRuns.Event> events = List.of(
                event(1, "CONTENT", "content", "hi"),
                event(2, "TOOL_CALL", "toolName", "listHosts"));

        var byMessage = ChatRunSegments.byMessage(List.of(snapshot(1, false, events),
                new AiChatRuns.Snapshot("run-2", "session", "COMPLETED", 1, 1, "", false,
                        List.of(), "PERSISTENT", null)));

        assertThat(byMessage).containsOnlyKeys(42L);
        assertThat(byMessage.get(42L)).hasSize(2);
    }

    @Test
    void linksOnlyCompleteStructuredApprovalReceipts() {
        String id = "task_3142597b8c334a6c";
        String receipt = ChatApprovalReceipt.waiting(id);
        assertThat(ChatRunSegments.extractApprovalTaskId(receipt)).isEqualTo(id);
        for (var invalid : List.of("待确认记录 " + id, "prefix " + receipt, receipt + " trailer",
                "{\"data\":" + receipt + "}", receipt.replace("WAITING_CONFIRMATION", "UNRELATED"),
                receipt.replace(id, id + "1"), "{\"status\":\"STALE\"," + receipt.substring(1))) {
            assertThat(ChatRunSegments.extractApprovalTaskId(invalid)).isNull();
        }
    }

    @Test
    void attachesApprovalTaskIdFromRiskConfirmationAwaitEvent() {
        List<AiChatRuns.Event> events = new ArrayList<>();
        events.add(event(1, "CONTENT", "content", "Running command."));
        events.add(event(2, "TOOL_CALL", "toolName", "executeScript"));
        ((ObjectNode) events.get(1).event()).put("callId", "call-risk-1");
        events.add(event(3, "AWAITING_INPUT", "waitKind", "RISK_CONFIRMATION"));
        ((ObjectNode) events.get(2).event()).put("callId", "call-risk-1").put("waitRef", "task_2db013a7858e45e4");

        List<AiChatSegmentVO> segments = ChatRunSegments.build(snapshot(1, false, events));

        assertThat(segments).hasSize(2);
        assertThat(segments.get(1).getKind()).isEqualTo("tool");
        assertThat(segments.get(1).getToolCallId()).isEqualTo("call-risk-1");
        assertThat(segments.get(1).getApprovalTaskId()).isEqualTo("task_2db013a7858e45e4");
        assertThat(segments.get(1).getPartStatus()).isEqualTo("WAITING_APPROVAL");
    }

    @Test
    void attachesAQuestionOnlyToTheWaitingToolCallInNewAndLegacyTranscripts() {
        var first = json.createObjectNode().put("type", "TOOL_CALL").put("toolName", "askUser").put("callId", "first");
        var second = first.deepCopy().put("callId", "second");
        var waiting = json.createObjectNode().put("type", "AWAITING_INPUT").put("waitKind", "QUESTION")
                .put("callId", "second").put("waitRef", "question-2");
        var run = snapshot(1, false, List.of(new AiChatRuns.Event(1, first),
                new AiChatRuns.Event(2, second), new AiChatRuns.Event(3, waiting)));
        assertThat(ChatRunSegments.build(run)).extracting(AiChatSegmentVO::getQuestionId)
                .containsExactly(null, "question-2");

        var stored = List.of(AiChatSegmentVO.builder().kind("tool").toolCallId("first").build(),
                AiChatSegmentVO.builder().kind("tool").toolCallId("second").build());
        ChatRunSegments.attachQuestionLinks(run, stored);
        assertThat(stored).extracting(AiChatSegmentVO::getQuestionId).containsExactly(null, "question-2");
    }

    @ParameterizedTest
    @CsvSource({
            ", task_0e325e78945645eb, WAITING_APPROVAL",
            "call_llm_99, , RUNNING"
    })
    void fallsBackOnlyWhenTheAwaitEventHasNoCallId(
            String waitCallId, String expectedApprovalTaskId, String expectedStatus) {
        List<AiChatRuns.Event> events = new ArrayList<>();
        events.add(event(1, "TOOL_CALL", "toolName", "executeScript"));
        ((ObjectNode) events.get(0).event()).put("callId", "stream-uuid-1");
        events.add(event(2, "AWAITING_INPUT", "waitKind", "RISK_CONFIRMATION"));
        ((ObjectNode) events.get(1).event()).put("callId", waitCallId).put("waitRef", "task_0e325e78945645eb");
        events.add(event(3, "TOOL_CALL", "toolName", "executeScript"));
        ((ObjectNode) events.get(2).event()).put("callId", "stream-uuid-2");
        events.add(event(4, "TOOL_RESULT", "toolResult",
                "{\"status\":\"DISPATCHED\",\"taskId\":\"task_fd6f523e01bf4f87\",\"confirmationTaskId\":\"task_3142597b8c334a6c\"}"));
        ((ObjectNode) events.get(3).event()).put("callId", "stream-uuid-2").put("toolName", "executeScript");

        List<AiChatSegmentVO> segments = ChatRunSegments.build(snapshot(1, false, events));

        assertThat(segments).hasSize(2);
        assertThat(segments.get(0).getApprovalTaskId()).isEqualTo(expectedApprovalTaskId);
        assertThat(segments.get(1).getApprovalTaskId()).isEqualTo("task_3142597b8c334a6c");
        assertThat(segments.get(0).getPartStatus()).isEqualTo(expectedStatus);
        assertThat(segments.get(1).getPartStatus()).isEqualTo("COMPLETED");
    }
}
