package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeChunkerTest {
    @Test
    void markdownTracksOriginalLinesAndRetainsWhitespaceAndUnclosedFences() {
        String text = "# Guide\r\nIntro  \r\n   ## Repeat ##\r\n    code\r\n### inside\r\n"
                + "````md\r\n```\r\n## hidden\r\n````\r\n##\r\nmore ## inline\r\n"
                + "## Repeat\r\n    ## indented\r\n##not-a-heading\r\n~~~shell\r\n## still fenced";
        var blocks = KnowledgeChunker.split("Manual", text, KnowledgeChunker.DEFAULT);
        assertThat(blocks).extracting(KnowledgeChunker.Block::title)
                .containsExactly("Introduction", "Repeat", "Section 3", "Repeat");
        assertThat(blocks).extracting(KnowledgeChunker.Block::firstLine).containsExactly(2, 3, 10, 12);
        assertThat(blocks).extracting(KnowledgeChunker.Block::lastLine).containsExactly(2, 9, 11, 16);
        assertThat(blocks.get(0).content()).isEqualTo("Intro  \r\n");
        assertThat(blocks.get(1).headingPath()).containsExactly("Guide", "Repeat");
        assertThat(blocks.get(1).content()).isEqualTo("    code\r\n### inside\r\n````md\r\n```\r\n## hidden\r\n````\r\n");
        assertThat(blocks.get(3).content()).isEqualTo("    ## indented\r\n##not-a-heading\r\n~~~shell\r\n## still fenced");
    }

    @Test
    void wholeLinesRespectFencesWhileLiteralsSplitEverywhereAndNeitherUsesRegex() {
        String text = "A[.*]Inline\r\n~~~\r\n[.*]\r\n~~~\r\n[.*]\r\n   B";
        var line = KnowledgeChunker.split("Doc", text, new KnowledgeChunker.Rule("LINE", 2, "[.*]"));
        assertThat(line).extracting(KnowledgeChunker.Block::content)
                .containsExactly("A[.*]Inline\r\n~~~\r\n[.*]\r\n~~~\r\n", "   B");
        assertThat(line.get(1).firstLine()).isEqualTo(6);
        var literal = KnowledgeChunker.split("Doc", text, new KnowledgeChunker.Rule("LITERAL", 2, "[.*]"));
        assertThat(literal).extracting(KnowledgeChunker.Block::content)
                .containsExactly("A", "Inline\r\n~~~\r\n", "\r\n~~~\r\n", "\r\n   B");
        assertThat(literal).extracting(KnowledgeChunker.Block::firstLine).containsExactly(1, 1, 3, 5);
        assertThat(KnowledgeChunker.split("Doc", text, new KnowledgeChunker.Rule("NONE", 2, null)))
                .singleElement().satisfies(b -> assertThat(b.content()).isEqualTo(text));
    }

    @Test
    void emptySectionsAreSkippedAndExcessInputIsRejectedAsAWhole() {
        var rule = new KnowledgeChunker.Rule("MARKDOWN", 3, null);
        assertThat(KnowledgeChunker.split("Doc", "# Document\n### Empty\n\n### A\nbody", rule))
                .singleElement().satisfies(b -> {
                    assertThat(b.title()).isEqualTo("A");
                    assertThat(b.firstLine()).isEqualTo(4);
                });
        assertThatThrownBy(() -> KnowledgeChunker.split("Doc", "### A\nbody\n".repeat(2049), rule))
                .isInstanceOf(BusinessException.class).hasMessage("TOO_MANY_KNOWLEDGE_BLOCKS");
        assertThatThrownBy(() -> new KnowledgeChunker.Rule("LINE", 2, "x".repeat(33)))
                .isInstanceOf(BusinessException.class).hasMessage("DELIMITER_TOO_LONG");
    }
}
