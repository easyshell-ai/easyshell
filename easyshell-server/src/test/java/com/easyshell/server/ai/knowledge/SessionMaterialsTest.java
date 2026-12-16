package com.easyshell.server.ai.knowledge;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ProjectKnowledgeService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SessionMaterialsTest {
    private final UserRepository users = mock(UserRepository.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private JdbcTemplate jdbc;
    private ProjectKnowledgeService project;
    private SessionMaterials materials;

    @BeforeEach
    void setup() {
        var database = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(database);
        for (long id : List.of(1L, 2L)) {
            var user = new User();
            user.setId(id);
            user.setStatus(1);
            when(users.findById(id)).thenReturn(Optional.of(user));
        }
        session("current", 7L);
        session("sibling", 7L);
        session("other", 8L);
        session("single", null);
        session("another", null);
        var access = new AiSessionAccess(sessions, new LiteUserAccess(users));
        project = new ProjectKnowledgeService(jdbc, new ObjectMapper(), access, new DataSourceTransactionManager(database));
        materials = new SessionMaterials(jdbc, access, new SensitiveDataFilter());
    }

    private void session(String id, Long cluster) {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,workspace_cluster_id) VALUES(?,1,?,0,?)",
                id, id, cluster);
        var session = new AiChatSession();
        session.setId(id);
        session.setWorkspaceClusterId(cluster);
        session.setUserId(1L);
        when(sessions.findById(id)).thenReturn(Optional.of(session));
    }

    @Test
    void attachedSourcesRequireBothTheContributorAndExactSessionAndDisappearOnRemoval() {
        var source = project.addSource("current", new ProjectKnowledgeService.SourceRequest(
                "ALERT", "Gateway", "https://internal.example/?secret=never-send",
                "## 502\nCheck upstream endpoints.\n## Certificate\nCheck expiry."), 2L);
        String ref = ref(2L, "current", "网关报502怎么查");
        assertThat(ref).startsWith("project:");
        assertThat(materials.search(1L, "current", "502", 5)).containsEntry("status", "NO_MATCH");
        assertThat(materials.search(2L, "sibling", "502", 5)).containsEntry("status", "NO_MATCH");
        assertThat(materials.read(2L, "current", ref, null, null)).containsEntry("content", "Check upstream endpoints.\n");
        assertThat(materials.read(2L, "current", ref, "NEXT", null))
                .containsEntry("title", "Certificate").containsEntry("content", "Check expiry.");
        assertThat(materials.read(2L, "sibling", ref, "NEXT", null)).doesNotContainKey("content");
        assertThat(materials.permitsReuse(1L, "current", ref)).isFalse();
        assertThat(materials.permitsReuse(2L, "current", ref)).isTrue();
        project.deleteSource("current", source.id(), 2L);
        assertThat(materials.permitsReuse(2L, "current", ref)).isFalse();
        assertThat(materials.read(2L, "current", ref, "CURRENT", null)).containsEntry("status", "UNAVAILABLE");
    }

    @Test
    void notesFollowTheStoredProjectButReferencesCannotTransferAcrossChatsOrActors() {
        var note = project.createForSession("current", 1L, "NOTE", "Runbook", "Kubernetes rollout", null, List.of());
        project.createForSession("single", 1L, "NOTE", "Standalone", "Kubernetes isolated", null, List.of());
        String ref = ref(2L, "sibling", "k8s");
        assertThat(materials.read(2L, "sibling", ref, null, null)).containsEntry("content", "Kubernetes rollout");
        assertThat(materials.search(2L, "other", "k8s", 5)).containsEntry("status", "NO_MATCH");
        assertThat(materials.search(2L, "another", "k8s", 5)).containsEntry("status", "NO_MATCH");
        assertThat(materials.search(2L, "single", "k8s", 5).toString()).contains("isolated").doesNotContain("rollout");
        assertThat(materials.permitsReuse(2L, "current", ref)).isFalse();
        assertThat(materials.permitsReuse(1L, "sibling", ref)).isFalse();
        jdbc.update("UPDATE ai_project_knowledge SET version=version+1 WHERE id=?", note.id());
        assertThat(materials.permitsReuse(2L, "sibling", ref)).isFalse();
        String replacement = ref(2L, "sibling", "k8s");
        assertThat(replacement).isNotEqualTo(ref);
        when(users.findById(2L)).thenReturn(Optional.empty());
        assertThat(materials.permitsReuse(2L, "sibling", replacement)).isFalse();
    }

    @Test
    void restrictedRowsAndReferenceUrlsNeverReachResultsOrNeighborWindows() {
        for (String kind : List.of("TASK_LOG", "URL")) {
            project.addSource("current", new ProjectKnowledgeService.SourceRequest(kind, "Marker", null, "hidden"), 1L);
        }
        for (String text : List.of("## Marker\nsummary\n## Other\npassword=hidden", "https://internal.example/hidden",
                "2026-12-14T08:11:59 ERROR hidden", "Bearer hidden")) {
            project.addSource("current", new ProjectKnowledgeService.SourceRequest("NOTE", "Marker", null, text), 1L);
        }
        project.createForSession("current", 1L, "NOTE", "Marker", "api_key=hidden", null, List.of());
        var plan = project.createForSession("current", 1L, "PLAN", "Marker", "hidden", null, List.of());
        project.pin("current", plan.id(), 1L);
        project.addSource("current", new ProjectKnowledgeService.SourceRequest(
                "ISSUE", "Marker", "https://private.example/hidden", "Safe observation"), 1L);
        var result = materials.search(1L, "current", "Marker", 10);
        assertThat(result.toString()).contains("Safe observation").doesNotContain("hidden", "https://", "password");
        assertThat((List<?>) result.get("items")).hasSize(1);
    }

    @Test
    void cursorsAreBoundToTheCurrentSectionAndSourceDigest() {
        var source = project.addSource("current", new ProjectKnowledgeService.SourceRequest("NOTE", "Long", null,
                "## Start\n" + "x".repeat(2100) + "\n## End\n" + "y".repeat(2100)), 1L);
        String ref = ref(1L, "current", "Start");
        var page = materials.read(1L, "current", ref, "CURRENT", null);
        assertThat(page).containsEntry("complete", false);
        String cursor = (String) page.get("nextCursor");
        assertThat(materials.read(1L, "current", ref, "CURRENT", cursor)).containsEntry("content", "x".repeat(100) + "\n");
        String next = (String) materials.read(1L, "current", ref, "NEXT", null).get("blockRef");
        assertThat(materials.read(1L, "current", next, "CURRENT", cursor)).doesNotContainKey("content");
        assertThat(materials.read(1L, "current", next, "NEXT", null)).doesNotContainKey("content");
        jdbc.update("UPDATE ai_chat_source_context SET content='changed' WHERE id=?", source.id());
        assertThat(materials.read(1L, "current", ref, "CURRENT", cursor)).doesNotContainKey("content");
        assertThat(materials.search(1L, "current", "changed", 5)).containsEntry("status", "NO_MATCH");
    }

    private String ref(Long actor, String session, String query) {
        var result = materials.search(actor, session, query, 5);
        assertThat(result).containsEntry("status", "HIT").containsEntry("coverage", "COMPLETE");
        assertThat(result.toString()).doesNotContain("never-send", "https://");
        var items = (List<?>) result.get("items");
        assertThat(items).hasSize(1);
        return (String) ((Map<?, ?>) items.get(0)).get("blockRef");
    }
}
