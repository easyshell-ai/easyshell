package com.easyshell.server.ai.orchestrator;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ChatResourceSelectionTest {
    @Test
    void parsesAllSelectedResourcesAndPreservesTheQuestion() {
        String skill = "ext_" + "a".repeat(40);
        String mcp = "ext_" + "b".repeat(40);
        var selection = ChatResourceSelection.parse("@mcp:" + mcp + " @knowledge:kb_team @skill:"
                + skill + "#references/check.md Check the handbook\nthen summarize.");

        assertThat(selection).isEqualTo(new ChatResourceSelection(skill, "references/check.md",
                mcp, "kb_team", "Check the handbook\nthen summarize."));
    }

    @Test
    void preservesPlainTextAndDoesNotTreatAnInlineMentionAsASelection() {
        String text = "  Explain @knowledge:kb_team";
        var selection = ChatResourceSelection.parse(text);
        assertThat(selection.selected()).isFalse();
        assertThat(selection.query()).isEqualTo(text);
    }
}
