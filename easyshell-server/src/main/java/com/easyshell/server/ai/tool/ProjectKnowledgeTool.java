package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ProjectKnowledgeService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** AI-maintained project notebook. The user reads these entries; only the model writes them. */
@Component
public class ProjectKnowledgeTool {
    private final ProjectKnowledgeService knowledge;
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;

    private final AiToolContext context;

    @Autowired
    public ProjectKnowledgeTool(ProjectKnowledgeService knowledge, SensitiveDataFilter filter, ObjectMapper json) {
        this(knowledge, filter, json, null);
    }

    private ProjectKnowledgeTool(ProjectKnowledgeService knowledge, SensitiveDataFilter filter, ObjectMapper json,
                                 AiToolContext context) {
        this.knowledge = knowledge;
        this.filter = filter;
        this.json = json;
        this.context = context;
    }

    public ProjectKnowledgeTool forContext(AiToolContext context) {
        return new ProjectKnowledgeTool(knowledge, filter, json, context);
    }

    private boolean available() {
        return context != null;
    }

    private String result(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception impossible) { return "{\"status\":\"ERROR\"}"; }
    }

    @Tool(description = "Read the project notes, plans and todos for this conversation. Entries persist across conversations in the same cluster; without a cluster they belong to the current session. The user can only view these entries.")
    public String listProjectKnowledge() {
        if (!available()) return "{\"status\":\"ERROR\",\"message\":\"PROJECT_KNOWLEDGE_CONTEXT_UNAVAILABLE\"}";
        return result(Map.of("status", "OK", "items",
                knowledge.listForSession(context.sessionId(), context.userId())));
    }

    @Tool(description = "Save a durable project note when the user asks you to remember something, or when you learn a project fact worth keeping. Notes are shared by sessions in the same cluster; without a cluster they stay in this session. The user cannot edit the note; use clear, factual text.")
    public String saveProjectNote(
            @ToolParam(description = "Short note title") String title,
            @ToolParam(description = "Note body") String body) {
        if (!available()) return "{\"status\":\"ERROR\",\"message\":\"PROJECT_KNOWLEDGE_CONTEXT_UNAVAILABLE\"}";
        try {
            var saved = knowledge.createForSession(context.sessionId(), context.userId(), "NOTE",
                    filter.filter(title), filter.filter(body), null, List.of());
            return result(Map.of("status", "SAVED", "id", saved.id(), "kind", "NOTE", "title", saved.title()));
        } catch (RuntimeException error) {
            return result(Map.of("status", "ERROR", "message", filter.filter(error.getMessage())));
        }
    }

    @Tool(description = "Proactively save a durable project plan for non-trivial work (multiple steps, investigations, changes or approval waits), then add one todo per concrete step with saveProjectTodo before starting. Use this for work that should be tracked across turns.")
    public String saveProjectPlan(
            @ToolParam(description = "Plan title") String title,
            @ToolParam(description = "Plan body, steps or acceptance criteria") String body) {
        if (!available()) return "{\"status\":\"ERROR\",\"message\":\"PROJECT_KNOWLEDGE_CONTEXT_UNAVAILABLE\"}";
        try {
            var saved = knowledge.createForSession(context.sessionId(), context.userId(), "PLAN",
                    filter.filter(title), filter.filter(body), null, List.of());
            return result(Map.of("status", "SAVED", "id", saved.id(), "kind", "PLAN", "title", saved.title()));
        } catch (RuntimeException error) {
            return result(Map.of("status", "ERROR", "message", filter.filter(error.getMessage())));
        }
    }

    @Tool(description = "Proactively add a concrete project todo for each step of a plan. Optionally attach it to a plan and declare dependencies on other todo ids from the same plan.")
    public String saveProjectTodo(
            @ToolParam(description = "Todo title") String title,
            @ToolParam(description = "Optional plan id returned by saveProjectPlan", required = false) String planId,
            @ToolParam(description = "Optional todo ids this todo depends on", required = false) List<String> dependsOn) {
        if (!available()) return "{\"status\":\"ERROR\",\"message\":\"PROJECT_KNOWLEDGE_CONTEXT_UNAVAILABLE\"}";
        try {
            var saved = knowledge.createForSession(context.sessionId(), context.userId(), "TODO",
                    filter.filter(title), "", planId, dependsOn == null ? List.of() : dependsOn);
            return result(Map.of("status", "SAVED", "id", saved.id(), "kind", "TODO", "title", saved.title()));
        } catch (RuntimeException error) {
            return result(Map.of("status", "ERROR", "message", filter.filter(error.getMessage())));
        }
    }

    @Tool(description = "Update an AI-maintained project todo by id: mark it done/undone, rename it, or change its plan/dependencies. Always update todos as work completes.")
    public String updateProjectTodo(
            @ToolParam(description = "Todo id from listProjectKnowledge or saveProjectTodo; an unambiguous prefix of at least 4 characters is accepted") String todoId,
            @ToolParam(description = "Optional new title", required = false) String title,
            @ToolParam(description = "Optional completed state", required = false) Boolean completed,
            @ToolParam(description = "Optional plan id; empty string detaches the todo", required = false) String planId,
            @ToolParam(description = "Optional replacement dependencies", required = false) List<String> dependsOn) {
        if (!available()) return "{\"status\":\"ERROR\",\"message\":\"PROJECT_KNOWLEDGE_CONTEXT_UNAVAILABLE\"}";
        try {
            var saved = knowledge.updateTodoForSession(context.sessionId(), context.userId(), todoId,
                    title == null ? null : filter.filter(title), completed, planId, dependsOn);
            return result(Map.of("status", "UPDATED", "id", saved.id(), "completed", saved.completed()));
        } catch (RuntimeException error) {
            return result(Map.of("status", "ERROR", "message", filter.filter(error.getMessage())));
        }
    }
}
