package com.easyshell.server.ai.service;

import com.easyshell.server.ai.assistant.GuardedAnswer;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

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
