package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ProjectKnowledgeServiceTest {
    private JdbcTemplate jdbc;
    private ProjectKnowledgeService knowledge;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:knowledge-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_session(id varchar PRIMARY KEY, workspace_cluster_id bigint, user_id bigint)");
        jdbc.update("INSERT INTO ai_chat_session VALUES('s1',7,1)");
        jdbc.update("INSERT INTO ai_chat_session VALUES('s2',0,1)");
        jdbc.update("INSERT INTO ai_chat_session VALUES('s3',0,1)");
        jdbc.update("INSERT INTO ai_chat_session VALUES('s4',7,1)");
        db.support.ProjectKnowledgeSchema.DDL.forEach(jdbc::execute);
        db.support.ChatSourceContextSchema.DDL.forEach(jdbc::execute);
        knowledge = new ProjectKnowledgeService(jdbc, new ObjectMapper(), mock(AiSessionAccess.class),
                new DataSourceTransactionManager(source));
    }

    @Test void todosAreReadyOnlyWhenDependenciesAreDone() {
        var plan = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "PLAN", "Plan", "Body",
                null, null, "s1", "s1"), 1L);
        var first = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "First", null,
                plan.id(), List.of(), null, null), 1L);
        var second = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "Second", null,
                plan.id(), List.of(first.id()), null, null), 1L);
        assertThat(second.ready()).isFalse();
        knowledge.update(first.id(), new ProjectKnowledgeService.UpdateRequest(null, null, true, null,
                null, null, first.version()), 1L);
        assertThat(knowledge.list(7L).stream().filter(v -> v.id().equals(second.id())).findFirst().orElseThrow().ready())
                .isTrue();
        assertThat(knowledge.contextForSession("s1")).contains("Project knowledge").contains("Second");
    }

    @Test void versionConflictIsRejected() {
        var note = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "NOTE", "Note", "Body",
                null, null, null, null), 1L);
        var updated = knowledge.update(note.id(), new ProjectKnowledgeService.UpdateRequest("Changed", null,
                null, null, null, null, note.version()), 1L);
        assertThat(updated.version()).isEqualTo(2);
        assertThatThrownBy(() -> knowledge.update(note.id(), new ProjectKnowledgeService.UpdateRequest("Stale",
                null, null, null, null, null, note.version()), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(409);
    }

    @Test void corruptedDependencyDataFailsWith500AndNoWrite() {
        var todo = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "Original", null,
                null, List.of(), null, null), 1L);
        jdbc.update("UPDATE ai_project_knowledge SET depends_on_json='{broken' WHERE id=?", todo.id());

        assertThatThrownBy(() -> knowledge.update(todo.id(), new ProjectKnowledgeService.UpdateRequest(
                "Changed", "Changed body", true, null, null, null, todo.version()), 1L))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(500));

        assertThat(jdbc.queryForObject("SELECT title FROM ai_project_knowledge WHERE id=?", String.class, todo.id()))
                .isEqualTo("Original");
        assertThat(jdbc.queryForObject("SELECT depends_on_json FROM ai_project_knowledge WHERE id=?", String.class,
                todo.id())).isEqualTo("{broken");
        assertThat(jdbc.queryForObject("SELECT version FROM ai_project_knowledge WHERE id=?", Long.class, todo.id()))
                .isEqualTo(todo.version());
    }

    @Test void crossPlanDependenciesAndCyclesAreRejected() {
        var planA = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "PLAN", "A", null,
                null, null, null, null), 1L);
        var planB = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "PLAN", "B", null,
                null, null, null, null), 1L);
        var a = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "a", null,
                planA.id(), List.of(), null, null), 1L);
        var b = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "b", null,
                planB.id(), List.of(), null, null), 1L);
        assertThatThrownBy(() -> knowledge.update(a.id(), new ProjectKnowledgeService.UpdateRequest(null, null,
                null, null, List.of(b.id()), null, a.version()), 1L))
                .isInstanceOf(BusinessException.class);
        var c = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "c", null,
                planA.id(), List.of(a.id()), null, null), 1L);
        assertThatThrownBy(() -> knowledge.update(a.id(), new ProjectKnowledgeService.UpdateRequest(null, null,
                null, null, List.of(c.id()), null, a.version()), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(409);
    }

    @Test void deletingAPlanDetachesItsTodosAndDeletingATodoRemovesItsEdges() {
        var plan = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "PLAN", "Plan", null,
                null, null, null, null), 1L);
        var first = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "First", null,
                plan.id(), List.of(), null, null), 1L);
        var second = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "Second", null,
                plan.id(), List.of(first.id()), null, null), 1L);
        knowledge.delete(first.id(), first.version());
        var afterTodo = knowledge.list(7L).stream().filter(v -> v.id().equals(second.id())).findFirst().orElseThrow();
        assertThat(afterTodo.dependsOn()).isEmpty();
        knowledge.delete(plan.id(), plan.version());
        var afterPlan = knowledge.list(7L).stream().filter(v -> v.id().equals(second.id())).findFirst().orElseThrow();
        assertThat(afterPlan.planId()).isNull();
    }

    @Test void aiSessionMethodsCreateAndCompleteTodos() {
        var plan = knowledge.createForSession("s1", 1L, "PLAN", "AI plan", "steps", null, List.of());
        var todo = knowledge.createForSession("s1", 1L, "TODO", "AI todo", "", plan.id(), List.of());
        assertThat(todo.planId()).isEqualTo(plan.id());
        assertThat(todo.completed()).isFalse();
        var done = knowledge.updateTodoForSession("s1", 1L, todo.id(), null, true, plan.id(), List.of());
        assertThat(done.completed()).isTrue();
        assertThat(knowledge.listForSession("s1", 1L)).extracting(ProjectKnowledgeService.KnowledgeView::id)
                .contains(plan.id(), todo.id());
    }

    @Test void todoUpdateAcceptsAnUnambiguousIdPrefix() {
        var todo = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "TODO", "Prefix", null,
                null, List.of(), "s1", null), 1L);
        var updated = knowledge.updateTodoForSession("s1", 1L, todo.id().substring(0, 8),
                null, true, null, null);
        assertThat(updated.completed()).isTrue();
        assertThat(updated.id()).isEqualTo(todo.id());
        assertThatThrownBy(() -> knowledge.updateTodoForSession("s1", 1L, todo.id().substring(0, 3),
                null, false, null, null))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
    }

    @Test void projectKnowledgeIsClusterWideAndStaysInSessionWithoutACluster() {
        var clusterNote = knowledge.createForSession("s1", 1L, "NOTE", "Cluster note", "shared", null, List.of());
        assertThat(knowledge.listForSession("s4", 1L)).extracting(ProjectKnowledgeService.KnowledgeView::id)
                .contains(clusterNote.id());

        var privateNote = knowledge.createForSession("s2", 1L, "NOTE", "Private note", "session only", null, List.of());
        var privateTodo = knowledge.createForSession("s2", 1L, "TODO", "Private todo", "", null, List.of());
        assertThat(knowledge.listForSession("s2", 1L)).extracting(ProjectKnowledgeService.KnowledgeView::id)
                .contains(privateNote.id(), privateTodo.id()).doesNotContain(clusterNote.id());
        assertThat(knowledge.listForSession("s3", 1L)).isEmpty();
        assertThat(knowledge.contextForSession("s3")).isNull();
        assertThat(knowledge.contextForSession("s2")).contains("Private note").doesNotContain("Cluster note");
        assertThatThrownBy(() -> knowledge.updateTodoForSession("s3", 1L, privateTodo.id(), null, true,
                null, List.of())).isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(409);
    }

    @Test void externalSourceContextIsUserSuppliedAndNeverFetched() {
        var source = knowledge.addSource("s1", new ProjectKnowledgeService.SourceRequest("ALERT",
                "Disk full", "https://alerts.example/1", "host A /var is 98%"), 1L);
        assertThat(source.contentDigest()).hasSize(64);
        assertThat(knowledge.sources("s1", 1L)).extracting(ProjectKnowledgeService.SourceView::title)
                .containsExactly("Disk full");
        assertThat(knowledge.contextForSession("s1")).contains("External source context")
                .contains("Disk full").contains("host A /var is 98%");
        knowledge.deleteSource("s1", source.id(), 1L);
        assertThat(knowledge.sources("s1", 1L)).isEmpty();
    }

    @Test void pinsArePerSessionAndProjectScoped() {
        var note = knowledge.create(new ProjectKnowledgeService.CreateRequest(7L, "NOTE", "Pinned", "Body",
                null, null, null, null), 1L);
        knowledge.pin("s1", note.id(), 1L);
        knowledge.pin("s1", note.id(), 1L);
        assertThat(knowledge.pins("s1", 1L)).extracting(ProjectKnowledgeService.KnowledgeView::id)
                .containsExactly(note.id());
        knowledge.unpin("s1", note.id(), 1L);
        assertThat(knowledge.pins("s1", 1L)).isEmpty();
    }
}
