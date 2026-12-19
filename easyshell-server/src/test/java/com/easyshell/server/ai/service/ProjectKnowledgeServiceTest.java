package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.ProjectKnowledgeTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ScopedOperationCallStore;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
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
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectKnowledgeServiceTest {
    private JdbcTemplate jdbc;
    private ProjectKnowledgeService knowledge;
    private AiSessionAccess access;
    private AiChatSessionRepository sessions;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(source);
        sessions = mock(AiChatSessionRepository.class);
        var users = mock(UserRepository.class);
        when(users.findById(1L)).thenReturn(Optional.of(activeUser(1L)));
        when(users.findById(2L)).thenReturn(Optional.of(activeUser(2L)));
        access = new AiSessionAccess(sessions, new LiteUserAccess(users));
        knowledge = new ProjectKnowledgeService(jdbc, new ObjectMapper(), access, new DataSourceTransactionManager(source));
        session("s1", 7L, 1L);
        session("s2", null, 1L);
        session("s3", null, 2L);
        session("s4", 7L, 2L);
        session("s5", 8L, 1L);
    }

    private static User activeUser(Long id) {
        var user = new User();
        user.setId(id);
        user.setStatus(1);
        return user;
    }

    private void session(String id, Long workspace, Long owner) {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,workspace_cluster_id) VALUES(?,?,?,0,?)",
                id, owner, id, workspace);
        var session = new AiChatSession();
        session.setId(id);
        session.setUserId(owner);
        session.setWorkspaceClusterId(workspace);
        when(sessions.findById(id)).thenReturn(Optional.of(session));
    }

    private ProjectKnowledgeService.KnowledgeView create(String sessionId, String kind, String title) {
        return knowledge.createForSession(sessionId, 1L, kind, title, "", null, List.of());
    }

    @Test void todosAreReadyOnlyWhenDependenciesAreDone() {
        var plan = create("s1", "PLAN", "Plan");
        var first = knowledge.createForSession("s1", 1L, "TODO", "First", "", plan.id(), List.of());
        var second = knowledge.createForSession("s4", 2L, "TODO", "Second", "", plan.id(), List.of(first.id()));
        assertThat(plan.linkedSessionId()).isEqualTo("s1");
        assertThat(second.ready()).isFalse();
        var updated = knowledge.updateTodoForSession("s4", 2L, first.id().substring(0, 8), null, true, null, null);
        assertThat(updated.id()).isEqualTo(first.id());
        assertThat(updated.completed()).isTrue();
        assertThat(updated.version()).isEqualTo(first.version() + 1);
        assertThat(knowledge.listForSession("s1", 1L)).filteredOn(item -> item.id().equals(second.id()))
                .extracting(ProjectKnowledgeService.KnowledgeView::ready).containsExactly(true);
    }

    @Test void corruptedDependencyDataFailsWith500AndNoWrite() {
        var todo = create("s1", "TODO", "Original");
        jdbc.update("UPDATE ai_project_knowledge SET depends_on_json='{broken' WHERE id=?", todo.id());

        assertThatThrownBy(() -> knowledge.updateTodoForSession("s1", 1L, todo.id(), "Changed", true, null, List.of()))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(500));
        assertThat(jdbc.queryForObject("SELECT title FROM ai_project_knowledge WHERE id=?", String.class, todo.id()))
                .isEqualTo("Original");
        assertThat(jdbc.queryForObject("SELECT version FROM ai_project_knowledge WHERE id=?", Long.class, todo.id()))
                .isEqualTo(todo.version());
    }

    @Test void crossPlanDependenciesAndCyclesAreRejected() {
        var planA = create("s1", "PLAN", "A");
        var planB = create("s1", "PLAN", "B");
        var a = knowledge.createForSession("s1", 1L, "TODO", "a", "", planA.id(), List.of());
        var b = knowledge.createForSession("s1", 1L, "TODO", "b", "", planB.id(), List.of());
        assertThatThrownBy(() -> knowledge.updateTodoForSession("s1", 1L, a.id(), null, null, null, List.of(b.id())))
                .hasMessage("KNOWLEDGE_DEPENDENCY_CROSS_PLAN");
        var c = knowledge.createForSession("s1", 1L, "TODO", "c", "", planA.id(), List.of(a.id()));
        assertThatThrownBy(() -> knowledge.updateTodoForSession("s1", 1L, a.id(), null, null, null, List.of(c.id())))
                .hasMessage("KNOWLEDGE_DEPENDENCY_CYCLE");
    }

    @Test void readsUseStoredClusterOrOriginSessionWithoutChangingLiteHistoryAccess() {
        var clusterNote = create("s1", "NOTE", "Cluster note");
        var sessionNote = create("s2", "NOTE", "Session note");
        assertThat(knowledge.listForSession("s4", 2L)).containsExactly(clusterNote);
        assertThat(knowledge.listForSession("s2", 2L)).containsExactly(sessionNote);
        assertThat(knowledge.listForSession("s3", 2L)).isEmpty();
        assertThat(knowledge.listForSession("s5", 1L)).isEmpty();
        assertThatThrownBy(() -> knowledge.listForSession("s2", 3L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        assertThatThrownBy(() -> knowledge.listForSession("absent", 1L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
    }

    @Test void modelWritesUseTheToolSessionAndRejectForeignEntriesAndReferences() throws Exception {
        var json = new ObjectMapper();
        var tx = new DataSourceTransactionManager(jdbc.getDataSource());
        var writes = new NotebookWrites(new ScopedOperationCallStore(jdbc, tx), access, json,
                knowledge, new ChatSessionTodoService(jdbc, access, tx), new SensitiveDataFilter());
        var tool = new ProjectKnowledgeTool(knowledge, writes, json);
        var local = new AiToolContext(1L, null, "s2", new AiToolContext.Global());
        var foreign = new AiToolContext(2L, null, "s3", new AiToolContext.Global());
        var cluster = new AiToolContext(1L, null, "s5", new AiToolContext.Global());
        var bound = tool.forContext(local);
        var other = tool.forContext(foreign);
        var otherCluster = tool.forContext(cluster);
        var plan = create("s2", "PLAN", "Plan");
        var clusterTodo = create("s1", "TODO", "Cluster todo");
        assertThat(tool.saveProjectNote("Unbound", "")).contains("PROJECT_KNOWLEDGE_CONTEXT_UNAVAILABLE");
        var created = ServerToolInvocation.call("create", local, "sessionTodos",
                () -> bound.saveProjectTodo("Session todo", plan.id(), List.of()));
        var result = json.readTree(created);
        assertThat(result.path("status").asText()).isEqualTo("SAVED");
        String id = result.path("id").asText();
        assertThat(ServerToolInvocation.<String>call("foreign", foreign, "sessionTodos",
                () -> other.updateProjectTodo(id, "Foreign", true, null, null))).contains("KNOWLEDGE_NOT_FOUND");
        assertThat(ServerToolInvocation.<String>call("plan", foreign, "sessionTodos",
                () -> other.saveProjectTodo("Foreign plan", plan.id(), null))).contains("KNOWLEDGE_PLAN_INVALID");
        assertThat(ServerToolInvocation.<String>call("dependency", foreign, "sessionTodos",
                () -> other.saveProjectTodo("Foreign dependency", null, List.of(id)))).contains("KNOWLEDGE_DEPENDENCY_INVALID");
        assertThat(ServerToolInvocation.<String>call("cluster", cluster, "sessionTodos",
                () -> otherCluster.updateProjectTodo(clusterTodo.id(), null, true, null, null))).contains("KNOWLEDGE_NOT_FOUND");
        assertThat(other.listProjectKnowledge()).doesNotContain("Session todo");
        assertThat(bound.listProjectKnowledge()).contains("Session todo");
        assertThat(knowledge.listForSession("s2", 1L)).filteredOn(item -> item.id().equals(id)).singleElement()
                .satisfies(todo -> {
                    assertThat(todo.originSessionId()).isEqualTo("s2");
                    assertThat(todo.workspaceClusterId()).isZero();
                    assertThat(todo.completed()).isFalse();
                });
    }

    @Test void externalSourcesStayWithTheSessionAndDoNotBecomeNotebookEntries() {
        var source = knowledge.addSource("s1", new ProjectKnowledgeService.SourceRequest("ALERT",
                "Disk full", "https://alerts.example/1", "host A /var is 98%"), 1L);
        assertThat(source.contentDigest()).hasSize(64);
        assertThat(knowledge.sources("s1", 2L)).containsExactly(source);
        assertThat(knowledge.sources("s4", 2L)).isEmpty();
        assertThat(knowledge.listForSession("s1", 1L)).isEmpty();
        assertThatThrownBy(() -> knowledge.sources("s1", 3L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        knowledge.deleteSource("s1", source.id(), 1L);
        assertThat(knowledge.sources("s1", 1L)).isEmpty();
    }

    @Test void pinsArePersonalAndScopedToTheSessionAndItsProject() {
        var note = create("s1", "NOTE", "Pinned");
        knowledge.pin("s1", note.id(), 1L);
        knowledge.pin("s1", note.id(), 1L);
        assertThat(knowledge.pins("s1", 1L)).containsExactly(note);
        assertThat(knowledge.pins("s1", 2L)).isEmpty();
        assertThat(knowledge.pins("s4", 1L)).isEmpty();
        assertThatThrownBy(() -> knowledge.pin("s2", note.id(), 1L)).hasMessage("KNOWLEDGE_NOT_IN_SESSION_PROJECT");
        knowledge.unpin("s1", note.id(), 2L);
        assertThat(knowledge.pins("s1", 1L)).containsExactly(note);
        knowledge.unpin("s1", note.id(), 1L);
        assertThat(knowledge.pins("s1", 1L)).isEmpty();
    }
}
