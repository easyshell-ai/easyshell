package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Private text turns have no shared session, queue, tools, or steer inputs. */
@Component
public class InquiryExecution {
    private final OrchestratorEngine engine;

    public InquiryExecution(OrchestratorEngine engine) {
        this.engine = engine;
    }

    public String answer(String conversationId, String runId, long actor, String provider, String model, String effort,
                         String evidence, List<Message> history, String question, Runnable revalidate) {
        if (actor <= 0 || conversationId == null || !conversationId.matches("inq_[0-9a-f]{48}")
                || runId == null || runId.isBlank() || revalidate == null) {
            throw new IllegalArgumentException("Invalid inquiry admission");
        }
        return execute(conversationId, runId, actor, provider, model, effort, messages(evidence, history, question),
                revalidate, OrchestratorEngine.Explanation.INQUIRY);
    }

    public String channel(String runId, long actor, String message, Runnable revalidate) {
        if (runId == null || runId.isBlank() || actor <= 0 || message == null || message.isBlank()
                || message.length() > 16000 || revalidate == null) throw new IllegalArgumentException("Invalid channel input");
        return execute(runId, runId, actor, null, null, null, List.of(new UserMessage(message)), revalidate,
                OrchestratorEngine.Explanation.CHANNEL);
    }

    public String script(long actor, String input, Runnable revalidate) {
        if (actor <= 0 || input == null || input.isBlank() || input.length() > 245_760 || revalidate == null) {
            throw new IllegalArgumentException("Invalid script input");
        }
        String runId = UUID.randomUUID().toString();
        return execute(runId, runId, actor, null, null, null, List.of(new UserMessage(input)), revalidate,
                OrchestratorEngine.Explanation.SCRIPT);
    }

    private String execute(String conversationId, String runId, long actor, String provider, String model, String effort,
                           List<Message> messages, Runnable revalidate, OrchestratorEngine.Explanation purpose) {
        var run = new OrchestrationRun(runId);
        var request = new OrchestratorRequest();
        request.setRun(run);
        request.setSessionId(conversationId);
        request.setUserId(actor);
        request.setExecutionMode(ChatExecutionMode.PLAN);
        request.setEnableTools(false);
        request.setProvider(provider);
        request.setModel(model);
        request.setReasoningEffort(effort);
        request.setHistory(messages);

        // The deadline includes queuing, admission and all chunks, not just idle time between chunks.
        try {
            engine.processPrivate(request, revalidate, purpose).then().block(OrchestratorEngine.EXPLANATION_TIMEOUT);
        } catch (RuntimeException failure) {
            run.cancel();
            throw failure;
        }
        // events() completes only after the root worker and every admitted ticket have exited.
        if (!run.quiescence().isDone() || run.isCancelled() || run.isFailed() || run.isWaitingInput()
                || run.response().isBlank()) {
            throw BusinessException.coded(502, switch (purpose) {
                case CHANNEL -> "CHANNEL_INVALID_ANSWER";
                case SCRIPT -> "SCRIPT_GENERATION_FAILED";
                default -> "OPS_INQUIRY_INVALID_ANSWER";
            });
        }
        revalidate.run();
        return purpose == OrchestratorEngine.Explanation.SCRIPT ? run.response() : run.response().strip();
    }

    private static List<Message> messages(String evidence, List<Message> history, String question) {
        if (evidence == null || evidence.isBlank() || question == null || question.isBlank() || question.length() > 2000
                || history == null || history.size() > 60 || history.size() % 2 != 0) {
            throw new IllegalArgumentException("Invalid inquiry context");
        }
        var messages = new ArrayList<Message>();
        int remaining = 24000;
        for (int i = 0; i < history.size(); i += 2) {
            if (!(history.get(i) instanceof UserMessage user) || !user.getMedia().isEmpty()
                    || !(history.get(i + 1) instanceof AssistantMessage reply) || reply.hasToolCalls()
                    || user.getText() == null || user.getText().isBlank() || reply.getText() == null || reply.getText().isBlank()
                    || user.getText().length() > 2000 || reply.getText().length() > 8000) {
                throw new IllegalArgumentException("Expected complete inquiry pairs");
            }
            remaining -= user.getText().length() + reply.getText().length();
            if (remaining < 0) throw new IllegalArgumentException("Inquiry history too large");
            // Replay only the stored text. Never forward provider metadata, references or reasoning parts.
            messages.add(new UserMessage(user.getText()));
            messages.add(new AssistantMessage(reply.getText()));
        }
        messages.add(new UserMessage("Pending approval (data):\n" + evidence + "\n\nOperator question:\n" + question));
        return List.copyOf(messages);
    }
}
