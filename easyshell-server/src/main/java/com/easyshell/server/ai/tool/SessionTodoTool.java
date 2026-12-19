package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.service.ChatSessionTodoService;
import com.easyshell.server.ai.service.NotebookWrites;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Session checklist for the current turn; separate from durable project todos. */
@Component
public class SessionTodoTool {
    private final ChatSessionTodoService todos;
    private final NotebookWrites writes;
    private final ObjectMapper json;

    private AiToolContext context;

    public SessionTodoTool(ChatSessionTodoService todos, NotebookWrites writes, ObjectMapper json) {
        this.todos = todos;
        this.writes = writes;
        this.json = json;
    }

    public SessionTodoTool forContext(AiToolContext context) {
        SessionTodoTool scoped = new SessionTodoTool(todos, writes, json);
        scoped.context = context;
        return scoped;
    }

    private String unavailable() {
        return NotebookWrites.rejected("SESSION_TODO_CONTEXT_UNAVAILABLE");
    }

    @Tool(description = "Read this session's short working checklist. The user can view it but cannot edit it.")
    public String readSessionTodos() {
        var call = ServerToolInvocation.current();
        if (context == null || call != null && (!context.equals(call.context())
                || !("sessionTodos".equals(call.toolName()) || "readSessionTodos".equals(call.toolName())))) return unavailable();
        try {
            var result = json.writeValueAsString(Map.of("status", "OK", "items",
                    todos.list(context.sessionId(), context.userId())));
            ServerToolInvocation.report(Status.SUCCEEDED, "SESSION_TODOS_READ");
            return result;
        } catch (Exception unavailable) {
            return NotebookWrites.failed("SESSION_TODOS_READ_FAILED");
        }
    }

    @Tool(description = "Replace this session's working checklist with a JSON array such as [{\"text\":\"inspect hosts\",\"state\":\"PENDING\"},{\"text\":\"verify backup\",\"state\":\"COMPLETED\"}]. States: PENDING, IN_PROGRESS, COMPLETED, CANCELLED. Use a short checklist for multi-step work and keep it updated as you progress. This is not the durable project todo list.")
    public String writeSessionTodos(
            @ToolParam(description = "JSON array of {text, state} items") String todosJson) {
        return context == null ? unavailable() : writes.replace(context, todosJson);
    }
}
