package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatSessionTodoService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** Session checklist for the current turn; separate from durable project todos. */
@Component
public class SessionTodoTool {
    private final ChatSessionTodoService todos;
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;

    private AiToolContext context;

    public SessionTodoTool(ChatSessionTodoService todos, SensitiveDataFilter filter, ObjectMapper json) {
        this.todos = todos;
        this.filter = filter;
        this.json = json;
    }

    public SessionTodoTool forContext(AiToolContext context) {
        SessionTodoTool scoped = new SessionTodoTool(todos, filter, json);
        scoped.context = context;
        return scoped;
    }

    private boolean available() {
        return context != null && context.userId() != null && context.sessionId() != null;
    }

    private String result(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception impossible) { return "{\"status\":\"ERROR\"}"; }
    }

    @Tool(description = "Read this session's short working checklist. The user can view it but cannot edit it.")
    public String readSessionTodos() {
        if (!available()) return "{\"status\":\"ERROR\",\"message\":\"SESSION_TODO_CONTEXT_UNAVAILABLE\"}";
        return result(java.util.Map.of("status", "OK",
                "items", todos.list(context.sessionId(), context.userId())));
    }

    @Tool(description = "Replace this session's working checklist with a JSON array such as [{\"text\":\"inspect hosts\",\"state\":\"PENDING\"},{\"text\":\"verify backup\",\"state\":\"COMPLETED\"}]. States: PENDING, IN_PROGRESS, COMPLETED, CANCELLED. Use a short checklist for multi-step work and keep it updated as you progress. This is not the durable project todo list.")
    public String writeSessionTodos(
            @ToolParam(description = "JSON array of {text, state} items") String todosJson) {
        if (!available()) return "{\"status\":\"ERROR\",\"message\":\"SESSION_TODO_CONTEXT_UNAVAILABLE\"}";
        try {
            JsonNode root = json.readTree(todosJson == null ? "[]" : todosJson);
            if (!root.isArray()) return "{\"status\":\"ERROR\",\"message\":\"TODOS_MUST_BE_ARRAY\"}";
            List<ChatSessionTodoService.Item> items = new ArrayList<>();
            for (JsonNode node : root) {
                if (!node.isObject()) continue;
                String text = node.path("text").asText("");
                if (text.isBlank()) continue;
                items.add(new ChatSessionTodoService.Item(filter.filter(text), node.path("state").asText("PENDING")));
            }
            return result(java.util.Map.of("status", "SAVED",
                    "items", todos.replace(context.sessionId(), context.userId(), items)));
        } catch (Exception error) {
            return result(java.util.Map.of("status", "ERROR", "message", filter.filter(error.getMessage())));
        }
    }
}
