package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.assistant.GuardedAnswer;
import com.easyshell.server.ai.model.vo.AiChatMessageVO;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatMessageServerSegmentsTest {
    private final ObjectMapper json = new ObjectMapper();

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
            "findCapabilities", "toolCatalog", "manageTools", "loadDocumentSkill", "listProjectKnowledge", "getTaskResult",
            "notebook", "sessionTodos", "utilities", "findFiles", "readFile"})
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
