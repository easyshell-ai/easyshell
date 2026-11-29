package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/** Ask the user a question and block this run until an answer, skip or rejection is recorded. */
@Component
public class AskUserTool {
    private final AiChatQuestionService questions;
    private AiToolContext context;

    public AskUserTool(AiChatQuestionService questions) {
        this.questions = questions;
    }

    public AskUserTool forContext(AiToolContext context) {
        AskUserTool scoped = new AskUserTool(questions);
        scoped.context = context;
        return scoped;
    }

    @Tool(description = "Ask the user a structured question when a decision, missing fact, or clarification is required. This is not a risk confirmation and never authorizes a dispatch. The question is durable; when suspension is enabled the run ends and resumes after the answer. The answer is returned as JSON.")
    public String askUser(
            @ToolParam(description = "Question text, at most 2000 characters") String question,
            @ToolParam(description = "Optional answer options, at most 10", required = false) List<String> options,
            @ToolParam(description = "Allow more than one option", required = false) Boolean multiple,
            @ToolParam(description = "Allow a free-text answer", required = false) Boolean allowText,
            @ToolParam(description = "Allow the user to skip the question", required = false) Boolean allowSkip,
            @ToolParam(description = "Optional shorter validity in seconds, at least 60; the server bounds it by ai.question.default-ttl (24h by default)", required = false) Integer timeoutSeconds) {
        if (context == null || context.userId() == null || context.sessionId() == null) {
            return "{\"status\":\"ERROR\",\"message\":\"USER_QUESTION_CONTEXT_UNAVAILABLE\"}";
        }
        return questions.ask(context, question, options, multiple, allowText, allowSkip, timeoutSeconds);
    }
}
