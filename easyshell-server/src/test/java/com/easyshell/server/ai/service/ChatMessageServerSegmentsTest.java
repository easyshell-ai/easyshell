package com.easyshell.server.ai.service;

import com.easyshell.server.ai.assistant.GuardedAnswer;
import com.easyshell.server.ai.channel.NotificationDeliveries;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiIterationMessage;
import com.easyshell.server.ai.model.vo.AiChatMessageVO;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ChatMessageServerSegmentsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void callbackEndDoesNotOverrideARejectionInLiveSealedAndRestoredSegments() throws Exception {
        var run = new OrchestrationRun();
        var id = run.newToolInvocationId();
        var denied = new ToolOutcome(id, "notebook", ToolOutcome.Status.REJECTED, "INVALID_PLAN");
        var call = AgentEvent.toolCall("notebook", "PRIVATE", "assistant", id);
        var result = AgentEvent.toolResult("notebook", "{\"status\":\"SUCCEEDED\"}", "assistant");
        result.setToolOutcome(denied);
        result.setCallId("wrong");
        assertThat(json.valueToTree(result).has("toolOutcome")).isFalse();
        result.setCallId(id);
        run.recordToolCall(id, "notebook", call.getToolArgs());
        run.recordToolResult(id, "notebook", result.getToolResult(), result.getToolOutcome());
        var segments = run.snapshotSegment().segments();
        assertThat(segments.get(0).getPartStatus()).isEqualTo("COMPLETED");
        assertThat(segments.get(0).getToolOutcome()).isEqualTo(denied);
        var snapshot = new AiChatRuns.Snapshot("r", "s", "COMPLETED", 1, 2, "", false, List.of(
                new AiChatRuns.Event(1, json.valueToTree(call)), new AiChatRuns.Event(2, json.valueToTree(result))),
                "PERSISTENT", 3L);
        assertThat(ChatRunSegments.build(snapshot)).isEqualTo(segments);
        String stored = ChatMessageServerSegments.encodeProcessData(segments);
        assertThat(stored).contains("INVALID_PLAN").doesNotContain("PRIVATE", "SUCCEEDED");
        run.resetSegmentAfterSeal(3L);
        var client = json.createObjectNode();
        client.set("serverSegments", json.readTree(stored.replace("REJECTED", "SUCCEEDED")).get("serverSegments"));
        client.putArray("toolCalls").add(client.get("serverSegments").get(0));
        var merged = ChatMessageServerSegments.mergeClientProcessData(stored, client.toString());
        assertThat(merged).doesNotContain("SUCCEEDED");
        assertThat(ChatMessageServerSegments.readServerSegments(merged)).isEqualTo(segments);
        assertThat(ChatMessageServerSegments.mergeClientProcessData(null, client.toString())).doesNotContain("toolOutcome");
        assertThat(ChatMessageServerSegments.readServerSegments(stored.replace("REJECTED", "UNRECOGNIZED")))
                .singleElement().satisfies(entry -> assertThat(entry.getToolOutcome()).isNull());
    }

    @Test
    void factsWithoutToolsSurviveReplayAndCannotBeReplacedByClientMetadata() {
        var facts = GuardedAnswer.Facts.notice("form_unavailable");
        var event = AgentEvent.builder().type(AgentEvent.Type.FACTS).facts(facts).build();
        var snapshot = new AiChatRuns.Snapshot("run", "s", "COMPLETED", 1, 1, "", false,
                List.of(new AiChatRuns.Event(1, json.valueToTree(event))), "PERSISTENT", 10L);
        var segments = ChatRunSegments.byMessage(List.of(snapshot)).get(10L);
        assertThat(segments).singleElement().satisfies(segment -> assertThat(segment.getFacts()).isEqualTo(facts));
        var data = ChatMessageServerSegments.encodeProcessData(segments);
        var forged = data.replace("form_unavailable", "form_ready");
        var merged = ChatMessageServerSegments.mergeClientProcessData(data, forged);
        assertThat(ChatMessageServerSegments.displayOnly(merged)).isTrue();
        assertThat(ChatMessageServerSegments.readServerSegments(merged)).isEqualTo(segments);
        assertThat(ChatMessageServerSegments.mergeClientProcessData(null, forged)).doesNotContain("form_ready");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pinExperience", "reuseOpsRepair", "listOpsRepairExperience", "getOpsRepairStatus",
            "findCapabilities", "toolCatalog", "manageTools", "loadDocumentSkill", "runSkillScript", "listProjectKnowledge", "getTaskResult",
            "notebook", "sessionTodos", "utilities", "findFiles", "readFile", "delegateTask", "sendNotification"})
    void liveEventsSealedSegmentsAndFallbackReplayKeepIdentityWithoutPayload(String tool) throws Exception {
        var run = new OrchestrationRun();
        run.recordToolCall("call-1", tool, "PRIVATE-args");
        var pending = run.snapshotSegment().segments().get(0);
        assertThat(pending.getToolArgs()).isEqualTo("{}");
        assertThat(pending.getToolResult()).isNull();
        run.recordToolResult("call-1", tool, "PRIVATE-result");
        run.append("shared answer");
        var segments = run.snapshotSegment().segments();
        var sealed = AgentEvent.steerAdmitted(2, 10L, "shared answer", null, segments, List.of());
        var call = AgentEvent.toolCall(tool, "PRIVATE-args", "assistant", "call-1");
        var result = AgentEvent.toolResult(tool, "PRIVATE-result", "assistant");
        result.setCallId("call-1");
        assertThat(json.writeValueAsString(List.of(call, result, sealed)))
                .contains("shared answer", "call-1", tool, "COMPLETED").doesNotContain("PRIVATE-");
        String stored = ChatMessageServerSegments.encodeProcessData(segments);
        assertThat(stored).contains("shared answer", "call-1", tool).doesNotContain("PRIVATE-");

        var snapshot = new AiChatRuns.Snapshot("run", "s", "COMPLETED", 1, 2, "", false, List.of(
                new AiChatRuns.Event(1, json.createObjectNode().put("type", "TOOL_CALL").put("callId", "call-1")
                        .put("toolName", tool).put("toolArgs", "PRIVATE-legacy")),
                new AiChatRuns.Event(2, json.createObjectNode().put("type", "TOOL_RESULT").put("callId", "call-1")
                        .put("toolName", tool).put("toolResult", "PRIVATE-truncated{"))), "PERSISTENT", 10L);
        assertThat(json.writeValueAsString(snapshot)).doesNotContain("PRIVATE-");
        assertThat(ChatRunSegments.byMessage(List.of(snapshot)).get(10L)).singleElement().satisfies(segment -> {
            assertThat(segment.getToolCallId()).isEqualTo("call-1");
            assertThat(segment.getPartStatus()).isEqualTo("COMPLETED");
            assertThat(segment.getToolResult()).isNotBlank().doesNotContain("PRIVATE-");
        });
    }

    @Test
    void rejectedNotificationHidesProposalInLiveEventsIterationHistoryAndRecovery() throws Exception {
        String name = "sendNotification";
        String args = "{\"message\":\"PRIVATE-body\",\"channelName\":\"PRIVATE-destination\",\"messageType\":\"info\"}";
        var call = AgentEvent.toolCall(name, args, "assistant", "proposal");
        call.setContent(args);
        ChatMessageServerSegments.protectEvidence(call);
        assertThat(call.getToolArgs()).isEqualTo("{}");
        assertThat(call.getContent()).isNull();
        var denied = AgentEvent.toolResult(name, json.writeValueAsString("NOTIFICATION_INVALID_CHANNEL"), "assistant");
        ChatMessageServerSegments.protectEvidence(denied);
        assertThat(denied.getToolResult()).isEqualTo("NOTIFICATION_INVALID_CHANNEL");

        var trace = new AiIterationMessage();
        trace.setToolName(name);
        trace.setToolArgs(args);
        trace.setContent(args);
        trace.setToolResult("{\"status\":\"REJECTED\",\"executed\":false,\"message\":\"PRIVATE-copy\"}");
        assertThat(trace.getToolArgs()).isNull();
        assertThat(trace.getContent()).isNull();
        assertThat(trace.getToolResult()).isEqualTo("{\"status\":\"REJECTED\",\"executed\":false}");

        var projection = json.createObjectNode().put("type", "RECOVERY_SNAPSHOT");
        var legacy = projection.putArray("presentationEvents").addObject().put("type", "TOOL_RESULT")
                .put("toolName", name).put("callId", "proposal").put("content", args).put("toolArgs", args);
        legacy.putObject("toolResult").put("status", "NOT_BOUND").put("executed", false).put("message", args);
        var restored = new AiChatRuns.Event(0, projection);
        assertThat(json.writeValueAsString(List.of(call, denied, trace, restored)))
                .contains("proposal", "NOT_BOUND", "NOTIFICATION_INVALID_CHANNEL").doesNotContain("PRIVATE-");
    }

    @Test
    void notificationReceiptsSurviveHistoryAndClientMergeWithoutLegacyPayloads() throws Exception {
        String name = "sendNotification";
        var receipt = new NotificationDeliveries.Receipt(List.of(new NotificationDeliveries.Channel("telegram",
                PushOutcome.DELIVERED, true, Map.of("target-1", PushOutcome.DELIVERED, "target-2", PushOutcome.UNKNOWN))));
        String safe = json.writeValueAsString(receipt);
        var result = json.readTree(safe);
        var channel = (ObjectNode) result.at("/channels/0");
        channel.put("message", "PRIVATE-body");
        var raw = json.createObjectNode();
        raw.putArray("serverSegments").addObject().put("kind", "tool").put("toolName", name)
                .put("toolCallId", "delivery").put("toolArgs", "PRIVATE-args").put("text", "PRIVATE-preview")
                .put("toolResult", result.toString()).put("partStatus", "COMPLETED");
        raw.putArray("toolCalls").addObject().put("toolName", name).put("toolArgs", "PRIVATE-copy").set("toolResult", result);
        var merged = ChatMessageServerSegments.mergeClientProcessData(raw.toString(), raw.toString());
        assertThat(merged).doesNotContain("PRIVATE-");
        assertThat(json.readTree(merged).at("/toolCalls/0/toolResult").asText()).isEqualTo(safe);
        assertThat(ChatMessageServerSegments.readServerSegments(merged)).singleElement().satisfies(tool -> {
            assertThat(tool.getToolArgs()).isEqualTo("{}");
            assertThat(tool.getToolResult()).isEqualTo(safe);
            assertThat(tool.getToolCallId()).isEqualTo("delivery");
        });
        var trace = new AiIterationMessage();
        trace.setToolName(name);
        trace.setToolResult(result.toString());
        assertThat(trace.getToolResult()).isEqualTo(safe);
        for (String unsafe : List.of(safe.replace("target-1", "PRIVATE-target"), safe.replace("UNKNOWN", "PRIVATE-outcome"),
                safe.replace("telegram", "PRIVATE-channel"), safe + " {}", "NOTIFICATION_PRIVATE")) {
            trace.setToolResult(unsafe);
            assertThat(trace.getToolResult()).isNull();
        }
    }

    @Test
    void delegationHistoryKeepsTheReceiptButNotTheTaskOrLegacyChildBody() throws Exception {
        String args = "{\"agentType\":\"expert\",\"prompt\":\"PRIVATE-task\",\"description\":\"PRIVATE-title\"}";
        String receipt = "{\"childSessionId\":\"child-1\",\"runId\":\"run-2\",\"status\":\"RUNNING\"}";
        var result = json.createObjectNode().put("childSessionId", "child-1").put("runId", "run-2")
                .put("status", "RUNNING").put("content", "PRIVATE-child").put("message", "PRIVATE-copy")
                .put("reason", "PRIVATE-free text");
        result.putObject("executed").put("prompt", "PRIVATE-nested");
        var segment = json.createObjectNode().put("kind", "tool").put("toolName", "delegateTask")
                .put("toolCallId", "call-3").put("toolArgs", args).put("toolResult", result.toString())
                .put("text", "PRIVATE-preview").put("partStatus", "COMPLETED");
        var raw = json.createObjectNode();
        raw.putArray("serverSegments").add(segment);
        var legacy = raw.putArray("toolCalls").addObject().put("toolName", "delegateTask").put("callId", "call-3");
        legacy.set("toolArgs", json.readTree(args));
        legacy.set("toolResult", result);
        var view = AiChatMessageVO.builder().role("assistant").content("public answer").processData(raw.toString())
                .segments(ChatMessageServerSegments.readServerSegments(raw.toString())).build();
        var trace = new AiIterationMessage();
        trace.setToolName("delegateTask");
        trace.setToolArgs(args);
        trace.setContent("PRIVATE-preview");
        trace.setToolResult(result.toString());
        var row = new AiChatMessage();
        row.setRole("tool");
        row.setToolName("delegateTask");
        row.setContent(result.toString());
        row.setProcessData(args);
        assertThat(json.writeValueAsString(List.of(view, trace, row))).contains("public answer", "call-3")
                .doesNotContain("PRIVATE-");
        assertThat(view.getSegments()).singleElement().satisfies(tool -> {
            assertThat(tool.getToolArgs()).isEqualTo("{}");
            assertThat(tool.getToolResult()).isEqualTo(receipt);
            assertThat(tool.getPartStatus()).isEqualTo("COMPLETED");
        });
        assertThat(trace.getToolResult()).isEqualTo(receipt);
        assertThat(row.getContent()).isEqualTo(receipt);
        String merged = ChatMessageServerSegments.mergeClientProcessData(raw.toString(), raw.toString());
        assertThat(merged).contains("serverSegments", "toolCalls").doesNotContain("PRIVATE-");
        assertThat(json.readTree(merged).at("/toolCalls/0/toolResult").asText()).isEqualTo(receipt);
    }

    @Test
    void delegationRecoveryScrubsTheIndependentProjectionAndKeepsRejectionFacts() throws Exception {
        String rejection = "{\"status\":\"REJECTED\",\"executed\":false,\"reason\":\"INVALID_AGENT_SLOT\",\"slots\":[\"expert\"]}";
        var result = AgentEvent.toolResult("delegateTask", rejection, "assistant");
        ChatMessageServerSegments.protectEvidence(result);
        assertThat(result.getToolResult()).isEqualTo(rejection);
        var event = json.createObjectNode().put("type", "RECOVERY_SNAPSHOT");
        var projection = event.putArray("presentationEvents");
        projection.addObject().put("type", "TOOL_CALL").put("toolName", "delegateTask").put("callId", "call-1")
                .put("toolArgs", "PRIVATE-truncated{").put("replyTextOffset", 17).put("content", "PRIVATE-copy");
        projection.addObject().put("type", "TOOL_RESULT").put("toolName", "delegateTask").put("callId", "call-1")
                .put("toolResult", rejection);
        projection.addObject().put("type", "STEER_ADMITTED").putArray("segments").addObject()
                .put("toolName", "delegateTask").put("toolArgs", "PRIVATE-sealed").put("text", "PRIVATE-copy");
        var restored = json.readValue(json.writeValueAsString(Map.of("sequence", 0, "event", event)),
                AiChatRuns.Event.class);
        var snapshot = new AiChatRuns.Snapshot("run", "s", "COMPLETED", 7, 9, "", false,
                List.of(restored), "PERSISTENT", 10L);
        assertThat(json.writeValueAsString(snapshot)).contains("delegateTask", "call-1").doesNotContain("PRIVATE-");
        assertThat(snapshot.presentationEvents().get(0).path("replyTextOffset").asInt()).isEqualTo(17);
        assertThat(snapshot.presentationEvents().get(1).path("toolResult").asText()).isEqualTo(rejection);
    }

    @Test
    void historyAndLateClientMergeSanitizeBothCopiesWithoutLosingOtherCalls() throws Exception {
        String raw = """
                {"serverSegments":[{"kind":"tool","toolName":"pinExperience","toolCallId":"pin",
                    "toolArgs":"PRIVATE-args","toolResult":"PRIVATE-result","text":"PRIVATE-copy"},
                  {"kind":"tool","toolName":"listHosts","toolResult":"public-host"}],
                 "toolCalls":[{"toolName":"reuseOpsRepair","toolArgs":"PRIVATE-grant"}]}
                """;
        var message = new AiChatMessage();
        message.setRole("assistant");
        message.setContent("shared answer");
        message.setProcessData(raw);
        var view = AiChatMessageVO.builder().role("assistant").content(message.getContent()).processData(raw)
                .segments(ChatMessageServerSegments.readServerSegments(raw)).build();
        assertThat(json.writeValueAsString(List.of(view, message))).contains("shared answer", "public-host")
                .doesNotContain("PRIVATE-");
        assertThat(view.getProcessData()).contains("toolCalls", "serverSegments").doesNotContain("PRIVATE-");
        String merged = ChatMessageServerSegments.mergeClientProcessData(raw, """
                {"thinkingLog":["still here"],"serverSegments":[{"kind":"tool","toolName":"forged"}],
                 "toolCalls":[{"toolName":"getOpsRepairStatus","toolResult":{"authorizations":["PRIVATE-id"]}}]}
                """);
        assertThat(merged).contains("pinExperience", "public-host", "still here").doesNotContain("PRIVATE-", "forged");
        assertThat(ChatMessageServerSegments.mergeClientProcessData(raw, "{bad update"))
                .contains("public-host").doesNotContain("PRIVATE-");
        view.setProcessData("{\"toolCalls\":[{\"toolName\":\"pinExperience\",\"toolArgs\":\"PRIVATE-cut");
        assertThat(view.getProcessData()).isNull();
        view.setToolName("getOpsRepairStatus");
        view.setContent("PRIVATE-legacy-tool-row");
        assertThat(json.writeValueAsString(view)).doesNotContain("PRIVATE-");
    }

    @Test
    void auditPreviewsOnlyHideRepairGrantMaterial() throws Exception {
        for (String audit : List.of("authority=AI_OPS_REUSE, evidence=ai_ops_authorization:7755",
                "AI_OPS_REPAIR_REVOKE | ai_ops_authorization/7755", "confirmation=task_7755, decision=ALWAYS")) {
            var event = AgentEvent.toolResult("queryAuditLogs", audit, "assistant");
            assertThat(json.writeValueAsString(event)).doesNotContain("7755", "ALWAYS");
        }
        assertThat(AgentEvent.toolResult("queryAuditLogs", "LOGIN: success", "assistant").getToolResult())
                .isEqualTo("LOGIN: success");
    }

    @Test
    void encodesAndReadsToolSegmentsAndSkipsTextOnly() {
        List<AiChatSegmentVO> textOnly = List.of(AiChatSegmentVO.builder().kind("text").text("hello").build());
        assertThat(ChatMessageServerSegments.encodeProcessData(textOnly)).isNull();

        List<AiChatSegmentVO> withTool = List.of(
                AiChatSegmentVO.builder().kind("text").text("checking disk").build(),
                AiChatSegmentVO.builder().kind("tool").toolCallId("c1").toolName("listHosts")
                        .toolArgs("{}").toolResult("host-1").build());
        String encoded = ChatMessageServerSegments.encodeProcessData(withTool);
        assertThat(encoded).contains("serverSegments").contains("listHosts");

        List<AiChatSegmentVO> restored = ChatMessageServerSegments.readServerSegments(encoded);
        assertThat(restored).hasSize(2);
        assertThat(restored.get(0).getKind()).isEqualTo("text");
        assertThat(restored.get(0).getText()).isEqualTo("checking disk");
        assertThat(restored.get(1).getKind()).isEqualTo("tool");
        assertThat(restored.get(1).getToolName()).isEqualTo("listHosts");
        assertThat(restored.get(1).getToolResult()).isEqualTo("host-1");
    }

    @Test
    void textOnlySourceAnswerKeepsItsExclusionThroughClientTraceWrites() {
        var stored = ChatMessageServerSegments.encodeProcessData(
                List.of(AiChatSegmentVO.builder().kind("text").text("WITHDRAWN").build()), true);
        assertThat(stored).doesNotContain("WITHDRAWN");
        assertThat(ChatMessageServerSegments.displayOnly(stored)).isTrue();
        assertThat(ChatMessageServerSegments.readServerSegments(stored)).isEmpty();
        for (String update : new String[]{null, "", "{broken", "[]", "{\"serverDisplayOnly\":false}",
                "{\"toolName\":\"searchKnowledge\",\"thinkingLog\":[\"update\"]}"}) {
            stored = ChatMessageServerSegments.mergeClientProcessData(stored, update);
            assertThat(ChatMessageServerSegments.displayOnly(stored)).isTrue();
        }
        var forged = ChatMessageServerSegments.mergeClientProcessData(null, "{\"serverDisplayOnly\":true}");
        assertThat(ChatMessageServerSegments.displayOnly(forged)).isFalse();
    }

    @Test
    void clientProcessDataCannotEraseOrForgeServerSegments() {
        List<AiChatSegmentVO> serverSegments = List.of(
                AiChatSegmentVO.builder().kind("tool").toolCallId("c1").toolName("getHostMetrics")
                        .toolArgs("{}").toolResult("93.6%").build());
        String existing = ChatMessageServerSegments.encodeProcessData(serverSegments);

        // Client update preserves serverSegments and drops any client-supplied serverSegments.
        String merged = ChatMessageServerSegments.mergeClientProcessData(existing,
                "{\"thinkingLog\":[\"step 1\"],\"serverSegments\":[{\"kind\":\"tool\",\"toolName\":\"forged\"}]}");
        assertThat(merged).contains("thinkingLog");
        List<AiChatSegmentVO> restored = ChatMessageServerSegments.readServerSegments(merged);
        assertThat(restored).singleElement().satisfies(seg -> {
            assertThat(seg.getToolName()).isEqualTo("getHostMetrics");
            assertThat(seg.getToolResult()).isEqualTo("93.6%");
        });

        // Client cannot forge serverSegments on a row that did not have them.
        String forged = ChatMessageServerSegments.mergeClientProcessData(null,
                "{\"thinkingLog\":[\"ok\"],\"serverSegments\":[{\"kind\":\"tool\",\"toolName\":\"forged\"}]}");
        assertThat(ChatMessageServerSegments.readServerSegments(forged)).isEmpty();
        assertThat(forged).contains("thinkingLog");
    }
}
