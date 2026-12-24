package com.easyshell.server.ai.extension;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.LinkedHashMap;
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void listsEveryPathAndPagesAnExactScriptThroughUnicodeBoundaries(boolean selected) throws Exception {
        var json = new ObjectMapper();
        var files = new LinkedHashMap<String, String>();
        for (int index = 0; index < 20; index++) files.put("references/" + "a".repeat(110) + index + ".md", "omitted");
        String path = "scripts/last.py";
        String script = "a".repeat(15_999) + "\uD83D\uDE80" + "b".repeat(20_000) + "end";
        files.put(path, script);
        String body = "Guide " + "x".repeat(18_000) + " final instructions";
        String definition = json.createObjectNode().put("content", body).set("files", json.valueToTree(files)).toString();
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        var db = new JdbcTemplate(source);
        db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(5,'operator','unused','USER',1)");
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat_catalog',5,'fixture',0)");
        db.update("""
                INSERT INTO ai_extension(id,kind,name,enabled,approval_mode,created_by)
                VALUES('ext_catalog','SKILL','tool',TRUE,?,5)
                """, selected ? "EACH_CALL" : "AUTO");
        db.update("""
                INSERT INTO ai_extension_revision(extension_id,revision,content_digest,definition_json,created_by)
                VALUES('ext_catalog',1,'digest',?,5),('ext_catalog',2,'next',?,5)
                """, definition, definition);
        var users = mock(LiteUserAccess.class);
        when(users.requireActive(5L)).thenReturn(new User());
        var service = new ExtensionService(db, users, json, mock(AuditLogService.class), mock(McpRemoteClient.class),
                new DataSourceTransactionManager(source), "");
        var reader = selected ? SkillChatTool.selected(service, context,
                SkillReferences.Selection.bind(service, context, "ext_catalog", null), new SkillReferences())
                : new SkillChatTool(service, context, service.publishedSkills(5L, "chat_catalog"));
        var first = json.readTree(reader.call(selected ? "{}" : "{\"skillId\":\"ext_catalog\"}"));
        String args = selected ? "{" : "{\"skillId\":\"ext_catalog\",";
        var last = json.readTree(reader.call(args + "\"offset\":" + first.required("nextOffset") + "}"));
        assertThat(first.required("content").asText() + last.required("content").asText()).startsWith(body).doesNotContain(path);
        assertThat(last.has("nextOffset")).isFalse();
        var paths = reader.call(args + "\"listFiles\":true}");
        assertThat(paths).hasSizeGreaterThan(2_000).contains(path).doesNotContain("omitted");
        String start = args + "\"path\":\"scripts/last.py\"";
        var page = json.readTree(reader.call(start + "}"));
        assertThat(page.get("nextOffset").asInt()).isEqualTo(15_999);
        StringBuilder collected = new StringBuilder();
        while (true) {
            String text = page.get("content").textValue();
            assertThat(text.length()).isBetween(1, 16_000);
            collected.append(text);
            if (!page.has("nextOffset")) break;
            page = json.readTree(reader.call(start + ",\"offset\":" + page.get("nextOffset") + "}"));
        }
        assertThat(collected.toString()).isEqualTo(script);
        assertThatThrownBy(() -> reader.call(start + ",\"offset\":16000}")).hasMessage("SKILL_ARGUMENTS_INVALID");
        var single = SkillChatTool.selected(service, context,
                SkillReferences.Selection.bind(service, context, "ext_catalog", path), new SkillReferences());
        assertThat(json.readTree(single.selectedMaterial()).path("nextOffset").asInt()).isEqualTo(15_999);
        assertThat(json.readTree(single.call("{\"offset\":15999}")).path("content").asText()).startsWith("\uD83D\uDE80");
        db.update("UPDATE ai_extension SET revision=2 WHERE id='ext_catalog'");
        assertThatThrownBy(() -> reader.call(start + ",\"offset\":15999}")).hasMessage("SKILL_NOT_AVAILABLE");
    }

    @Test
    void selectedFileCannotReadTheRestOfThePackageOrCatalog() {
        var selected = SkillChatTool.selected(extensions, context,
                new SkillReferences.Selection(5L, "chat_catalog", "ext_catalog", "scripts/one.sh", 7), new SkillReferences());
        for (String args : List.of("{\"skillId\":\"ext_other\"}", "{\"path\":\"scripts/two.sh\"}",
                "{\"path\":\"../one.sh\"}", "{\"listFiles\":true}", "{\"cursor\":\"other\"}")) {
            assertThatThrownBy(() -> selected.call(args)).isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        }
        verifyNoInteractions(extensions);
    }
}
