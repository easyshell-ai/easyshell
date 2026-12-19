package com.easyshell.server.ai.service;

import com.easyshell.server.ai.capability.OperationTool;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.ProjectKnowledgeTool;
import com.easyshell.server.ai.tool.SessionTodoTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ScopedOperationCallStore;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NotebookWritesTest {
    private static final AiToolContext CONTEXT = new AiToolContext(1L, null, "session", new AiToolContext.Global());
    private static final String NOTE = """
            {"operation":"saveProjectNote","arguments":{"title":"PRIVATE_LABEL","body":"PRIVATE_TEXT"}}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private JdbcTemplate jdbc;
    private ProjectKnowledgeTool direct;
    private OperationTool notebook;
    private OperationTool todos;
    private int writes;
    private int readbacks;
    private boolean loseAck;
    private boolean loseReservationAck;
    private boolean failLookup;
    private boolean rollback;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(source);
        var session = new AiChatSession();
        session.setId("session");
        when(access.requireReadable("session", 1L)).thenReturn(session);
        when(access.requireReadable("session", 2L)).thenReturn(session);
        bind(CONTEXT);
    }

    private void bind(AiToolContext context) {
        var ledger = new DataSourceTransactionManager(jdbc.getDataSource()) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                boolean lookup = TransactionSynchronizationManager.isCurrentTransactionReadOnly();
                if (lookup) {
                    readbacks++;
                    if (failLookup) throw new IllegalStateException("PRIVATE_LOOKUP");
                }
                super.doCommit(status);
                if (!lookup && loseReservationAck) throw new IllegalStateException("PRIVATE_RESERVATION");
            }
        };
        var writer = new DataSourceTransactionManager(jdbc.getDataSource()) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                writes++;
                if (rollback) throw new IllegalStateException("PRIVATE_ROLLBACK");
                super.doCommit(status);
                if (loseAck) throw new IllegalStateException("PRIVATE_ACK");
            }
        };
        var project = new ProjectKnowledgeService(jdbc, json, access, writer);
        var checklist = new ChatSessionTodoService(jdbc, access, writer);
        var receipts = new NotebookWrites(new ScopedOperationCallStore(jdbc, ledger), access, json, project,
                checklist, new SensitiveDataFilter());
        direct = new ProjectKnowledgeTool(project, receipts, json).forContext(context);
        var groups = OperationTool.from(List.of(ToolCallbacks.from(direct,
                new SessionTodoTool(checklist, receipts, json).forContext(context))));
        notebook = groups.get(0);
        todos = groups.get(1);
    }

    private ServerToolInvocation.Captured<String> invoke(String id, OperationTool tool, String input) {
        return ServerToolInvocation.capture(id, CONTEXT, tool.getToolDefinition().name(), () -> tool.call(input));
    }

    private String checklist(String text) throws Exception {
        return json.writeValueAsString(Map.of("operation", "writeSessionTodos", "arguments", Map.of("todosJson",
                json.writeValueAsString(List.of(Map.of("text", text, "state", "PENDING"))))));
    }

    @Test void committedButUnacknowledgedCreateUsesOnlyTheReceiptAndDoesNotMergeOtherInvocations() throws Exception {
        loseAck = true;
        var first = invoke("app1", notebook, NOTE);
        assertThat(first.failure()).isNull();
        assertThat(first.admitted()).isTrue();
        assertThat(first.outcome()).isEqualTo(new ToolOutcome("app1", "notebook", Status.SUCCEEDED, "PROJECT_NOTE_SAVED"));
        String id = jdbc.queryForObject("SELECT id FROM ai_project_knowledge", String.class);
        assertThat(json.readTree(first.value()).path("id").asText()).isEqualTo(id);
        assertThat(first.value()).doesNotContain("PRIVATE");
        assertThat(jdbc.queryForObject("SELECT result_text FROM ai_resource_tool_call", String.class))
                .contains(id).doesNotContain("PRIVATE").hasSizeLessThan(128);
        assertThat(readbacks).isOne();
        bind(CONTEXT);
        var replay = invoke("app1", notebook, NOTE);
        assertThat(replay.admitted()).isFalse();
        assertThat(replay.outcome()).isEqualTo(first.outcome());
        assertThat(replay.value()).contains(id);
        assertThat(writes).isOne();
        assertThat(invoke("app2", notebook, NOTE).outcome().status()).isEqualTo(Status.SUCCEEDED);
        assertThat(writes).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_project_knowledge", Integer.class)).isEqualTo(2);
    }

    @Test void identityContextOperationAndArgumentsMustAllMatch() {
        assertThat(notebook.call(NOTE)).contains("NOTEBOOK_INVOCATION_INVALID");
        var other = new AiToolContext(2L, null, "session", new AiToolContext.Global());
        assertThat(ServerToolInvocation.capture("wrong", other, "notebook", () -> notebook.call(NOTE))
                .outcome().status()).isEqualTo(Status.REJECTED);
        assertThat(ServerToolInvocation.capture("wrong", CONTEXT, "sessionTodos", () -> notebook.call(NOTE))
                .outcome().status()).isEqualTo(Status.REJECTED);
        assertThat(ServerToolInvocation.capture("wrong", CONTEXT, "saveProjectNote", () -> notebook.call(NOTE))
                .outcome().status()).isEqualTo(Status.REJECTED);
        assertThat(invoke("invalid", notebook, "{}").outcome().status()).isEqualTo(Status.REJECTED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_resource_tool_call", Integer.class)).isZero();
        assertThat(invoke("same", notebook, NOTE).outcome().status()).isEqualTo(Status.SUCCEEDED);
        for (var changed : List.of(NOTE.replace("saveProjectNote", "saveProjectPlan"), NOTE.replace("PRIVATE_TEXT", "other"))) {
            assertThat(invoke("same", notebook, changed).outcome().status()).isEqualTo(Status.UNKNOWN);
        }
        bind(other);
        var denied = ServerToolInvocation.capture("same", other, "notebook", () -> notebook.call(NOTE));
        assertThat(denied.outcome().status()).isEqualTo(Status.UNKNOWN);
        assertThat(denied.value()).doesNotContain("PRIVATE", "\"id\"");
        assertThat(writes).isOne();
    }

    @Test void individuallyRegisteredCallbacksKeepTheirExactBinding() {
        var result = ServerToolInvocation.capture("individual", CONTEXT, "saveProjectNote",
                () -> direct.saveProjectNote("PRIVATE_LABEL", "PRIVATE_TEXT"));
        assertThat(result.outcome().status()).isEqualTo(Status.SUCCEEDED);
        assertThat(invoke("individual", notebook, NOTE).outcome().status()).isEqualTo(Status.UNKNOWN);
        assertThat(ServerToolInvocation.capture("other", CONTEXT, "saveProjectPlan",
                () -> direct.saveProjectNote("PRIVATE_LABEL", "PRIVATE_TEXT")).outcome().status()).isEqualTo(Status.REJECTED);
        assertThat(writes).isOne();
    }

    @Test void rollbackRetainsReservationAndChecklistAndCannotRunTheWriterAgain() throws Exception {
        var saved = invoke("first", todos, checklist("original"));
        assertThat(saved.outcome().status()).isEqualTo(Status.SUCCEEDED);
        rollback = true;
        var unknown = invoke("next", todos, checklist("replacement"));
        assertThat(unknown.admitted()).isTrue();
        assertThat(unknown.outcome().status()).isEqualTo(Status.UNKNOWN);
        assertThat(unknown.value()).doesNotContain("PRIVATE").contains("\"retryable\":false");
        rollback = false;
        assertThat(invoke("next", todos, checklist("replacement")).outcome()).isEqualTo(unknown.outcome());
        assertThat(writes).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_resource_tool_call WHERE invocation_id='next'", String.class))
                .isEqualTo("STARTED");
        assertThat(jdbc.queryForObject("SELECT todo_text FROM ai_chat_session_todo", String.class)).isEqualTo("original");
    }

    @Test void uncertainReservationAndForeignReceiptNeverAuthorizeAWriter() {
        loseReservationAck = true;
        var uncertain = invoke("reserve", notebook, NOTE);
        assertThat(uncertain.admitted()).isFalse();
        assertThat(uncertain.outcome().status()).isEqualTo(Status.UNKNOWN);
        assertThat(uncertain.value()).doesNotContain("PRIVATE");
        assertThat(readbacks).isOne();
        loseReservationAck = false;
        assertThat(invoke("reserve", notebook, NOTE).outcome()).isEqualTo(uncertain.outcome());
        jdbc.update("UPDATE ai_resource_tool_call SET state='SUCCEEDED',result_text=? WHERE invocation_id='reserve'",
                "{\"status\":\"SUCCEEDED\",\"message\":\"PRIVATE\"}");
        var invalid = invoke("reserve", notebook, NOTE);
        assertThat(invalid.outcome()).isEqualTo(uncertain.outcome());
        assertThat(invalid.value()).doesNotContain("PRIVATE");
        assertThat(writes).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_project_knowledge", Integer.class)).isZero();
    }

    @Test void lostAcknowledgementWithFailedLookupStaysUnknownUntilExactReadback() throws Exception {
        loseAck = failLookup = true;
        var unknown = invoke("checklist", todos, checklist("PRIVATE_ORIGINAL"));
        assertThat(unknown.outcome().status()).isEqualTo(Status.UNKNOWN);
        assertThat(unknown.value()).doesNotContain("PRIVATE");
        assertThat(jdbc.queryForObject("SELECT result_text FROM ai_resource_tool_call", String.class)).doesNotContain("PRIVATE");
        loseAck = failLookup = false;
        assertThat(invoke("later", todos, checklist("PRIVATE_NEW")).outcome().status()).isEqualTo(Status.SUCCEEDED);
        var replay = invoke("checklist", todos, checklist("PRIVATE_ORIGINAL"));
        assertThat(replay.outcome().status()).isEqualTo(Status.SUCCEEDED);
        assertThat(replay.value()).doesNotContain("PRIVATE");
        assertThat(writes).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT todo_text FROM ai_chat_session_todo", String.class)).isEqualTo("PRIVATE_NEW");
    }

    @Test void todoUpdateRecoveryReturnsOriginalCompletionAndNeverBumpsTheVersionTwice() throws Exception {
        var plan = invoke("plan", notebook, NOTE.replace("saveProjectNote", "saveProjectPlan"));
        String planId = json.readTree(plan.value()).get("id").asText();
        String input = """
                {"operation":"saveProjectTodo","arguments":{"title":"step","planId":"%s"}}
                """.formatted(planId);
        String id = json.readTree(invoke("todo", todos, input).value()).get("id").asText();
        String update = """
                {"operation":"updateProjectTodo","arguments":{"todoId":"%s","completed":true}}
                """.formatted(id);
        loseAck = true;
        var first = invoke("update", todos, update);
        assertThat(first.outcome()).isEqualTo(new ToolOutcome("update", "sessionTodos", Status.SUCCEEDED, "PROJECT_TODO_UPDATED"));
        assertThat(invoke("undo", todos, update.replace("true", "false")).outcome().status()).isEqualTo(Status.SUCCEEDED);
        var replay = invoke("update", todos, update);
        assertThat(json.readTree(replay.value()).get("completed").booleanValue()).isTrue();
        assertThat(jdbc.queryForObject("SELECT version FROM ai_project_knowledge WHERE id=?", Long.class, id)).isEqualTo(3L);
        assertThat(jdbc.queryForObject("SELECT completed FROM ai_project_knowledge WHERE id=?", Boolean.class, id)).isFalse();
    }

    @Test void unsupportedExplicitStateCannotReplaceAnExistingChecklist() throws Exception {
        assertThat(invoke("saved", todos, checklist("existing")).outcome().status()).isEqualTo(Status.SUCCEEDED);
        var blocked = invoke("blocked", todos, checklist("replacement").replace("PENDING", "BLOCKED"));
        assertThat(blocked.admitted()).isFalse();
        assertThat(blocked.outcome()).isEqualTo(new ToolOutcome("blocked", "sessionTodos", Status.REJECTED, "SESSION_TODO_ITEM_INVALID"));
        assertThat(writes).isOne();
        assertThat(jdbc.queryForObject("SELECT todo_text FROM ai_chat_session_todo", String.class)).isEqualTo("existing");
    }

    @Test void tooManyDistinctDependenciesRejectBothCreateAndUpdateWithoutPartialSuccess() throws Exception {
        var ids = new java.util.ArrayList<String>();
        for (int i = 0; i < 51; i++) {
            var saved = invoke("seed" + i, todos, """
                    {"operation":"saveProjectTodo","arguments":{"title":"dependency"}}
                    """);
            ids.add(json.readTree(saved.value()).required("id").asText());
        }
        var accepted = new java.util.ArrayList<>(ids.subList(0, 50));
        accepted.add(ids.get(0));
        var input = json.writeValueAsString(Map.of("operation", "saveProjectTodo", "arguments",
                Map.of("title", "original", "dependsOn", accepted)));
        var saved = invoke("limit", todos, input);
        assertThat(saved.outcome().status()).isEqualTo(Status.SUCCEEDED);
        String id = json.readTree(saved.value()).required("id").asText();
        for (String op : List.of("saveProjectTodo", "updateProjectTodo")) {
            var args = json.createObjectNode().put("title", "changed");
            args.set("dependsOn", json.valueToTree(ids));
            if (op.equals("updateProjectTodo")) args.put("todoId", id);
            var rejected = invoke(op, todos, json.writeValueAsString(Map.of("operation", op, "arguments", args)));
            assertThat(rejected.admitted()).isFalse();
            assertThat(rejected.outcome()).isEqualTo(new ToolOutcome(op, "sessionTodos", Status.REJECTED, "KNOWLEDGE_DEPENDENCY_LIMIT"));
        }
        assertThat(writes).isEqualTo(52);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_project_knowledge", Integer.class)).isEqualTo(52);
        var stored = jdbc.queryForObject("SELECT depends_on_json FROM ai_project_knowledge WHERE id=? AND version=1 AND title='original'", String.class, id);
        assertThat(json.readTree(stored)).isEqualTo(json.valueToTree(ids.subList(0, 50)));
    }

    @Test void invalidItemsDoNotClearAListAndSharedReadHasItsOwnOutcome() throws Exception {
        invoke("saved", todos, checklist("existing"));
        var malformed = invoke("bad", todos, """
                {"operation":"writeSessionTodos","arguments":{"todosJson":"[null]"}}
                """);
        assertThat(malformed.admitted()).isFalse();
        assertThat(malformed.outcome().status()).isEqualTo(Status.REJECTED);
        var read = invoke("read", todos, "{\"operation\":\"readSessionTodos\",\"arguments\":{}}");
        assertThat(read.outcome().status()).isEqualTo(Status.SUCCEEDED);
        assertThat(read.value()).contains("existing");
        assertThat(invoke("project", todos, "{\"operation\":\"listProjectKnowledge\",\"arguments\":{}}")
                .outcome().status()).isEqualTo(Status.SUCCEEDED);
        assertThat(writes).isOne();
    }
}
