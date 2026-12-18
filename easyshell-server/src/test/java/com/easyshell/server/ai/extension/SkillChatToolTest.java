package com.easyshell.server.ai.extension;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SkillChatToolTest {
    private final ExtensionService extensions = mock(ExtensionService.class);
    private final AiToolContext context = new AiToolContext(5L, null, "chat_catalog", new AiToolContext.Global());
    private final SkillChatTool tool = new SkillChatTool(extensions, context,
            List.of(new ExtensionService.PublishedSkill("ext_catalog", 7)));

    @Test
    void loadsBodyAndReferenceAgainstTheSameCatalogRevision() {
        when(extensions.loadDiscoveredSkill(5L, "chat_catalog", "ext_catalog", 7, null)).thenReturn("Guide body");
        when(extensions.loadDiscoveredSkill(5L, "chat_catalog", "ext_catalog", 7, "references/region.md"))
                .thenReturn("Regional reference");

        when(extensions.skillPage(5L, "chat_catalog", 0, 8)).thenReturn(List.of(
                new ExtensionService.SkillMetadata("ext_catalog", "catalog", "Public catalog guide", 7)));
        assertThat(tool.getToolDefinition().description()).doesNotContain("Public catalog guide", "ext_catalog", "Guide body", "Regional reference");
        assertThat(tool.call("{}")).contains("Public catalog guide", "ext_catalog").doesNotContain("Guide body");
        assertThat(tool.call("{\"skillId\":\"ext_catalog\"}")).isEqualTo("Guide body");
        assertThat(tool.call("{\"skillId\":\"ext_catalog\",\"path\":\"references/region.md\"}"))
                .isEqualTo("Regional reference");
    }

    @Test
    void rejectsUnlistedSkillsAndModelSuppliedVersions() {
        assertThatThrownBy(() -> tool.call("{\"cursor\":\"unknown\"}")).hasMessage("SKILL_CURSOR_INVALID");
        assertThatThrownBy(() -> tool.call("{\"cursor\":\"next\",\"skillId\":\"ext_catalog\"}")).hasMessage("SKILL_ARGUMENTS_INVALID");
        assertThatThrownBy(() -> tool.call("{\"skillId\":\"ext_unlisted\"}"))
                .hasMessage("SKILL_NOT_AVAILABLE");
        assertThatThrownBy(() -> tool.call("{\"skillId\":\"ext_catalog\",\"revision\":1}"))
                .hasMessage("SKILL_ARGUMENTS_INVALID");
        verifyNoInteractions(extensions);
    }
}
