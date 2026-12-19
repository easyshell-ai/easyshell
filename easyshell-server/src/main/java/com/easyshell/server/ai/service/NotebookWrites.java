package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ScopedOperationCallStore;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** One local mutation per trusted server invocation. Only compact, versioned facts enter the ledger. */
@Service
public class NotebookWrites {
    private enum Operation {
        PROJECT_NOTE_SAVED("notebook", "saveProjectNote", "NOTE"),
        PROJECT_PLAN_SAVED("notebook", "saveProjectPlan", "PLAN"),
        PROJECT_TODO_SAVED("sessionTodos", "saveProjectTodo", "TODO"),
        PROJECT_TODO_UPDATED("sessionTodos", "updateProjectTodo", "TODO"),
        SESSION_TODOS_SAVED("sessionTodos", "writeSessionTodos", null);

        private final String group;
        private final String method;
        private final String kind;

        Operation(String group, String method, String kind) {
            this.group = group;
            this.method = method;
            this.kind = kind;
        }

        boolean accepts(String name) { return group.equals(name) || method.equals(name); }
    }

    private final ScopedOperationCallStore calls;
    private final AiSessionAccess sessions;
    private final ObjectMapper json;
    private final ProjectKnowledgeService knowledge;
    private final ChatSessionTodoService todos;
    private final SensitiveDataFilter filter;

    public NotebookWrites(ScopedOperationCallStore calls, AiSessionAccess sessions, ObjectMapper json,
                          ProjectKnowledgeService knowledge, ChatSessionTodoService todos, SensitiveDataFilter filter) {
        this.calls = calls;
        this.sessions = sessions;
        this.json = json;
        this.knowledge = knowledge;
        this.todos = todos;
        this.filter = filter;
    }

    public String note(AiToolContext context, String title, String body) {
        return create(context, Operation.PROJECT_NOTE_SAVED, title, body, null, List.of());
    }

    public String plan(AiToolContext context, String title, String body) {
        return create(context, Operation.PROJECT_PLAN_SAVED, title, body, null, List.of());
    }

    public String todo(AiToolContext context, String title, String planId, List<String> dependsOn) {
        return create(context, Operation.PROJECT_TODO_SAVED, title, "", planId, dependsOn);
    }

    private String create(AiToolContext context, Operation operation, String title, String body, String planId,
                          List<String> dependsOn) {
        return execute(context, operation, claim -> knowledge.createForSession(context.sessionId(), context.userId(),
                operation.kind, filter.filter(title), filter.filter(body), planId, dependsOn, claim),
                title, body, planId, dependsOn);
    }

    public String update(AiToolContext context, String todoId, String title, Boolean completed, String planId,
                         List<String> dependsOn) {
        return execute(context, Operation.PROJECT_TODO_UPDATED, claim -> knowledge.updateTodoForSession(
                context.sessionId(), context.userId(), todoId, title == null ? null : filter.filter(title),
                completed, planId, dependsOn, claim), todoId, title, completed, planId, dependsOn);
    }

    public String replace(AiToolContext context, String input) {
        var items = new ArrayList<ChatSessionTodoService.Item>();
        try {
            JsonNode root = json.reader().withFeatures(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(input);
            if (!root.isArray()) return rejected("TODOS_MUST_BE_ARRAY");
            if (root.size() > ChatSessionTodoService.MAX_TODOS) return rejected("SESSION_TODO_LIST_INVALID");
            for (var node : root) {
                if (!node.path("text").isTextual() || node.has("state") && !node.path("state").isTextual()) {
                    return rejected("SESSION_TODO_ITEM_INVALID");
                }
                items.add(new ChatSessionTodoService.Item(filter.filter(node.get("text").textValue()),
                        node.path("state").asText("PENDING")));
            }
        } catch (Exception invalid) {
            return rejected("SESSION_TODO_LIST_INVALID");
        }
        return execute(context, Operation.SESSION_TODOS_SAVED,
                claim -> todos.replace(context.sessionId(), context.userId(), items, claim), input);
    }

    private String execute(AiToolContext context, Operation operation, Consumer<Claim> writer, Object... arguments) {
        var invocation = ServerToolInvocation.current();
        if (invocation == null || context == null || !context.equals(invocation.context())
                || !operation.accepts(invocation.toolName()) || !invocation.id().matches("[A-Za-z0-9_.:-]{1,128}")) {
            return rejected("NOTEBOOK_INVOCATION_INVALID");
        }
        String digest;
        Long workspace;
        try {
            var session = sessions.requireReadable(context.sessionId(), context.userId());
            if (!context.sessionId().equals(session.getId())) return rejected("NOTEBOOK_SESSION_INVALID");
            workspace = session.getWorkspaceClusterId();
            byte[] intent = json.writeValueAsBytes(new Object[]{"notebook.v1", invocation.id(), invocation.toolName(),
                    context.scope().getClass().getSimpleName(), context, workspace, operation, arguments});
            digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(intent));
        } catch (BusinessException denied) {
            return rejected("NOTEBOOK_SESSION_INVALID");
        } catch (Exception unavailable) {
            return failed("NOTEBOOK_INTENT_UNAVAILABLE");
        }

        Claim claim = null;
        try {
            claim = new Claim(operation, calls.reserveLocal(invocation.id(), digest), workspace);
            writer.accept(claim);
            if (claim.response != null) return success(operation, claim.response);
        } catch (RuntimeException failure) {
            if (claim != null && !claim.admitted && failure instanceof BusinessException denied
                    && denied.getCode() >= 400 && denied.getCode() < 500) {
                return rejected(denied.getErrorCode() == null ? "NOTEBOOK_WRITE_REJECTED" : denied.getErrorCode());
            }
        }
        // A duplicate, lost commit acknowledgement or interrupted write never authorizes a second writer.
        try {
            var result = calls.committedResult(invocation.id(), digest);
            if (result != null) return success(operation, restore(operation, result));
        } catch (RuntimeException unavailable) {
            // Invalid or inaccessible evidence is inconclusive.
        }
        ServerToolInvocation.report(Status.UNKNOWN, "NOTEBOOK_WRITE_UNKNOWN");
        return "{\"status\":\"UNKNOWN\",\"retryable\":false}";
    }

    static final class Claim {
        private final Operation operation;
        private final ScopedOperationCallStore.LocalReservation reservation;
        final Long workspace;
        private boolean admitted;
        private Map<String, ?> response;

        private Claim(Operation operation, ScopedOperationCallStore.LocalReservation reservation, Long workspace) {
            this.operation = operation;
            this.reservation = reservation;
            this.workspace = workspace;
        }

        void admit() {
            if (admitted) throw new IllegalStateException("Invocation already admitted");
            admitted = true;
            ServerToolInvocation.admitted();
        }

        void saved(ProjectKnowledgeService.KnowledgeView entry) {
            if (!admitted || !entry.kind().equals(operation.kind)) throw new IllegalStateException();
            reservation.complete(prefix(operation) + entry.id() + ":" + entry.version() + ":" + entry.completed());
            onCommit(operation == Operation.PROJECT_TODO_UPDATED
                    ? Map.of("status", "UPDATED", "id", entry.id(), "completed", entry.completed())
                    : Map.of("status", "SAVED", "id", entry.id(), "kind", entry.kind(), "title", entry.title()));
        }

        void replaced(List<ChatSessionTodoService.TodoView> items) {
            if (!admitted || operation != Operation.SESSION_TODOS_SAVED) throw new IllegalStateException();
            reservation.complete(prefix(operation) + items.size());
            onCommit(Map.of("status", "SAVED", "items", items));
        }

        private void onCommit(Map<String, ?> result) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { response = result; }
            });
        }
    }

    private static String prefix(Operation operation) { return "nb1:" + operation.name() + ":"; }

    /** Replay the original identity, never a newer version or another checklist's contents. */
    private static Map<String, ?> restore(Operation operation, String receipt) {
        String prefix = prefix(operation);
        if (receipt.length() > 128 || !receipt.startsWith(prefix)) throw new IllegalArgumentException();
        String payload = receipt.substring(prefix.length());
        if (operation == Operation.SESSION_TODOS_SAVED) {
            int count = Integer.parseInt(payload);
            if (count < 0 || count > ChatSessionTodoService.MAX_TODOS || !payload.equals(Integer.toString(count))) {
                throw new IllegalArgumentException();
            }
            return Map.of("status", "SAVED", "count", count);
        }
        var parts = payload.split(":", -1);
        if (parts.length != 3) throw new IllegalArgumentException();
        String id = UUID.fromString(parts[0]).toString();
        long version = Long.parseLong(parts[1]);
        boolean completed = Boolean.parseBoolean(parts[2]);
        boolean update = operation == Operation.PROJECT_TODO_UPDATED;
        if (!payload.equals(id + ":" + version + ":" + completed)
                || (update ? version < 2 : version != 1 || completed)) throw new IllegalArgumentException();
        return update ? Map.of("status", "UPDATED", "id", id, "completed", completed)
                : Map.of("status", "SAVED", "id", id, "kind", operation.kind);
    }

    private String success(Operation operation, Map<String, ?> response) {
        ServerToolInvocation.report(Status.SUCCEEDED, operation.name());
        try { return json.writeValueAsString(response); }
        catch (Exception unavailable) { return "{\"status\":\"COMMITTED\",\"retryable\":false}"; }
    }

    public static String rejected(String code) { return error(Status.REJECTED, code); }
    public static String failed(String code) { return error(Status.FAILED, code); }

    private static String error(Status status, String code) {
        if (!code.matches("[A-Z][A-Z0-9_]{0,95}")) code = "NOTEBOOK_WRITE_REJECTED";
        ServerToolInvocation.report(status, code);
        return "{\"status\":\"ERROR\",\"message\":\"" + code + "\"}";
    }
}
