package com.easyshell.server.ai.orchestrator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    @ParameterizedTest
    @ValueSource(strings = {"@record:ops:1 @record:ops:2 Compare", "@knowledge:kb_test @record:ops:7 Why?",
            "@record:ops_plan:2 @knowledge:kb_test Explain", "@block:external:actor Read",
            "@record:ops:002 Inspect", "@record:security_scan:0 Inspect", "@record:ops:1~cursor Read"})
    void invalidOrMixedReferenceNeverFallsThroughAsAnOrdinaryRequest(String text) {
        var selection = ChatResourceSelection.parse(text);
        assertThat(selection.selected()).isTrue();
        assertThat(selection.invalidReference()).isTrue();
    }

    @Test
    void readOnlyDraftMarkersAreStrippedWithoutConvertingThemIntoOperationTargets() {
        var ref = ChatResourceSelection.parse(" @record:security_scan:42 Why did it stop?");
        assertThat(ref.recordRef()).isEqualTo("security_scan:42");
        assertThat(ref.query()).isEqualTo("Why did it stop?");
        assertThat(ref.invalidReference()).isFalse();
        String id = "local:kbe_runbook:3:" + "a".repeat(64) + ":7";
        var block = ChatResourceSelection.parse("@block:" + id + " Explain section seven");
        assertThat(block.blockRef()).isEqualTo(id);
        assertThat(block.query()).isEqualTo("Explain section seven");
        assertThat(block.invalidReference()).isFalse();
    }
}
