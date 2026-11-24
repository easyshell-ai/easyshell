package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatMessageServerSegmentsTest {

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
