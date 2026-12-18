package com.easyshell.server.ai.context;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SummaryTranscriptTest {
    private final SensitiveDataFilter filter = new SensitiveDataFilter();

    @Test
    void preservesPreambleAndWholeExchangesInInputOrder() {
        var tool = row(6, "tool", "result");
        tool.setToolName("lookup");
        tool.setToolCallId("private-call");
        tool.setProcessData("private-trace");
        tool.setServerToolResultsJson("private-results");
        tool.setServerTargetRefsJson("private-targets");
        var rows = List.of(row(9, "system", "setup"), row(2, "background", "context"),
                row(3, "user", "first"), row(4, "assistant", null), tool, row(7, "assistant", "done"),
                row(8, "user", "second"), row(10, "user", "third"));

        assertThat(SummaryTranscript.exchanges(rows, filter, 1)).containsExactly(
                "[SYSTEM #9]\nsetup\n[BACKGROUND #2]\ncontext\n",
                "[USER #3]\nfirst\n[ASSISTANT #4]\n\n[TOOL #6 tool=lookup]\nresult\n[ASSISTANT #7]\ndone\n",
                "[USER #8]\nsecond\n", "[USER #10]\nthird\n");
    }

    @Test
    void filtersWholeRowsBeforeFormattingAndRetainsLongTextThroughTheLastCharacter() {
        String prefix = "  a🚀\r\n" + "x".repeat(50_000);
        String suffix = "\n  end🚀 \t";
        var rows = List.of(row(1, "user", prefix + " password=example" + suffix),
                row(2, "assistant", "reply"), row(3, "user", "next"));

        assertThat(SummaryTranscript.exchanges(rows, filter, 4)).containsExactly(
                "[USER #1]\n" + prefix + " password=***" + suffix + "\n[ASSISTANT #2]\nreply\n",
                "[USER #3]\nnext\n");
    }

    @Test
    void emitsNoEmptyBlocksAndKeepsStandalonePreamble() {
        assertThat(SummaryTranscript.exchanges(List.of(), filter, 0)).isEmpty();
        assertThat(SummaryTranscript.exchanges(List.of(row(1, null, "🚀")), filter, 0))
                .containsExactly("[UNKNOWN #1]\n🚀\n");
    }

    private static AiChatMessage row(long id, String role, String content) {
        var row = new AiChatMessage();
        row.setId(id);
        row.setRole(role);
        row.setContent(content);
        return row;
    }
}
