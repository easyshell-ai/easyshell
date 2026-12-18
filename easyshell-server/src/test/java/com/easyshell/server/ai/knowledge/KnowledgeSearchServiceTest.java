package com.easyshell.server.ai.knowledge;

import com.easyshell.server.ai.tool.KnowledgeBaseTool;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class KnowledgeSearchServiceTest {
    private final KnowledgeSource lessons = mock(KnowledgeSource.class);
    private final KnowledgeSource connector = mock(KnowledgeSource.class);
    private KnowledgeSearchService search;
    private KnowledgeBaseService knowledge;
    private String base;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        knowledge = new KnowledgeBaseService(jdbc);
        base = knowledge.createBase(7L, new KnowledgeBaseService.BaseRequest("One", null, true, null)).id();
        when(lessons.kind()).thenReturn("experience");
        when(connector.kind()).thenReturn("external");
        search = new KnowledgeSearchService(jdbc, List.of(lessons, connector));
        clearInvocations(lessons, connector);
    }

    @Test
    void actorAndSelectedSourceAreCheckedBeforeAnyDispatchIncludingReadAndContinuation() {
        when(connector.search(7L, "workflow", 10, "cx")).thenReturn(List.of(hit("external:a")));
        when(lessons.search(7L, "workflow", 5, null)).thenReturn(List.of(hit("experience:a")));
        when(lessons.read(7L, "experience:a", "CURRENT", "cursor", null))
                .thenReturn(Map.of("blockRef", "experience:a", "content", "next window"));
        assertThatThrownBy(() -> search.retrieve(null, "workflow", null, 5, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> search.retrieve(7L, "workflow", base, 5, "cx"))
                .isInstanceOf(BusinessException.class);
        assertThat(search.retrieve(7L, "workflow", base, 5, null)).containsEntry("status", "NO_MATCH");
        assertThat(search.retrieveLocal(7L, "workflow", null, 5)).containsEntry("status", "NO_MATCH");
        assertThatThrownBy(() -> search.read(7L, "experience:a", base, null, "cursor", null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> search.read(7L, "external:a", null, "CURRENT", null, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> search.read(7L, "experience:a", null, null, null, "cx"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(lessons, connector);
        assertThat(search.retrieve(7L, "workflow", null, 5, null)).containsEntry("items", List.of(hit("experience:a")));
        assertThat(search.read(7L, "experience:a", null, null, "cursor", null)).containsEntry("content", "next window");
        verifyNoInteractions(connector);
        clearInvocations(lessons);
        assertThat(search.retrieve(7L, "workflow", null, 1000, "cx")).containsEntry("items", List.of(hit("external:a")));
        verify(connector).search(7L, "workflow", 10, "cx");
        verifyNoInteractions(lessons);
    }

    @Test
    void revokedActorCannotReuseAPreviouslyBoundToolOrDelegateToASource() {
        var users = mock(LiteUserAccess.class);
        when(users.requireActive(8L)).thenThrow(new BusinessException(403, "Account suspended"));
        var checked = new KnowledgeSearchService(jdbc, List.of(lessons, connector), users);
        clearInvocations(lessons, connector);
        assertThatThrownBy(() -> checked.retrieve(8L, "workflow", null, 5, "cx"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> checked.read(8L, "experience:prior", null, "CURRENT", null, null))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(lessons, connector);
    }

    @Test
    void selectedBaseFailuresNeverBecomeAnEmptySuccessOrAManualFallback() {
        new KnowledgeBaseSeeder(jdbc).run(null);
        var legacy = new KnowledgeBaseTool(knowledge, Optional.of(search)).forContext(8L, "ops", base);
        assertThat(legacy.searchKnowledge("workflow", 1)).contains("NO_MATCH").doesNotContain("Workflow authoring");
        var patch = new KnowledgeBaseService.BasePatch();
        patch.setEnabled(false);
        knowledge.updateBase(7L, base, patch);
        assertThat(search.retrieve(8L, "workflow", base, 5, null))
                .containsEntry("status", "UNAVAILABLE").containsEntry("coverage", "UNAVAILABLE");
        assertThat(legacy.searchKnowledge("workflow", 5)).contains("UNAVAILABLE")
                .doesNotContain("NO_MATCH", "built-in", "Workflow authoring");
        verifyNoInteractions(lessons, connector);
        when(lessons.search(8L, "workflow", 5, null)).thenThrow(new IllegalStateException("private failure detail"));
        var response = search.retrieve(8L, "workflow", null, 5, null);
        assertThat(response).containsEntry("status", "HIT").containsEntry("coverage", "PARTIAL");
        assertThat(response.toString()).contains("Workflow authoring").doesNotContain("private failure detail");
        verifyNoInteractions(connector);
    }

    @Test
    void previewSaveRetrieveAndBlockReadShareTheAuthenticatedActorAndWireContract() throws Exception {
        var auth = new UsernamePasswordAuthenticationToken(9L, null, List.of());
        var users = mock(LiteUserAccess.class);
        User actor = new User();
        actor.setId(9L);
        when(users.requireActive(auth)).thenReturn(actor);
        var mvc = MockMvcBuilders.standaloneSetup(new KnowledgeBaseController(knowledge, users),
                new KnowledgeSearchController(search, users)).build();
        var json = new ObjectMapper();
        String root = "/api/v1/knowledge";
        String path = root + "/bases/" + base + "/documents";
        var form = new LinkedHashMap<>(Map.of("title", "Manual", "content", "## First\nfirst body\n## Second\nlast"));
        var preview = mvc.perform(post(path + "/preview").principal(auth).contentType("application/json")
                        .content(json.writeValueAsBytes(form))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blockCount").value(2)).andExpect(jsonPath("$.data.blocks[0].title").value("First"))
                .andReturn();
        form.put("previewDigest", json.readTree(preview.getResponse().getContentAsByteArray()).at("/data/previewDigest").asText());
        var saved = mvc.perform(post(path).principal(auth).contentType("application/json").content(json.writeValueAsBytes(form)))
                .andExpect(status().isOk()).andReturn();
        var id = json.readTree(saved.getResponse().getContentAsByteArray()).at("/data/id").asText();
        mvc.perform(get(path + "/" + id).principal(auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.operatedBy").value(9)).andExpect(jsonPath("$.data.mode").value("MARKDOWN"));
        var result = mvc.perform(post(root + "/retrieve").principal(auth).contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("query", "first", "baseId", base))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("HIT"))
                .andExpect(jsonPath("$.data.items[0].documentId").value(id))
                .andExpect(jsonPath("$.data.items[0].snippet").value("first body\n")).andReturn();
        var ref = json.readTree(result.getResponse().getContentAsByteArray()).at("/data/items/0/blockRef").asText();
        mvc.perform(get(root + "/blocks/{ref}", ref).principal(auth).param("direction", "NEXT").param("baseId", base))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content").value("last"))
                .andExpect(jsonPath("$.data.complete").value(true)).andExpect(jsonPath("$.data.revision").value("0"));
        assertThat(search.read(9L, ref, "other", "CURRENT", null, null)).doesNotContainKey("content");
        var manuals = new KnowledgeBaseTool(knowledge, Optional.of(search));
        var other = knowledge.createBase(9L, new KnowledgeBaseService.BaseRequest("Two", null, true, null)).id();
        assertThat(manuals.forContext(9L, "worker", base).localBlocks().readKnowledgeBlock(ref, "NEXT", null))
                .containsEntry("content", "last");
        assertThat(manuals.forContext(9L, "worker", other).localBlocks().readKnowledgeBlock(ref, "NEXT", null))
                .doesNotContainKey("content");
        verifyNoInteractions(lessons, connector);
    }

    private static Map<String, Object> hit(String ref) {
        return Map.of("blockRef", ref, "source", ref.substring(0, ref.indexOf(':')), "title", "title",
                "snippet", "snippet", "revision", "1");
    }
}
