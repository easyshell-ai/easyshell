package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** Private text turns have no shared session, queue, tools, or steer inputs. */
@Component
public class InquiryExecution {
    private final OrchestratorEngine engine;

    public InquiryExecution(OrchestratorEngine engine) {
        this.engine = engine;
    }

    public String channel(String runId, long actor, String message, Runnable revalidate) {
        if (runId == null || runId.isBlank() || actor <= 0 || message == null || message.isBlank()
                || message.length() > 16000 || revalidate == null) throw new IllegalArgumentException("Invalid channel input");
        return execute(runId, actor, message, revalidate, OrchestratorEngine.Explanation.CHANNEL);
    }

    public String script(long actor, String input, Runnable revalidate) {
        if (actor <= 0 || input == null || input.isBlank() || input.length() > 245_760 || revalidate == null) {
            throw new IllegalArgumentException("Invalid script input");
        }
        return execute(UUID.randomUUID().toString(), actor, input, revalidate, OrchestratorEngine.Explanation.SCRIPT);
    }

    private String execute(String runId, long actor, String input, Runnable revalidate, OrchestratorEngine.Explanation purpose) {
        var run = new OrchestrationRun(runId);
        var request = new OrchestratorRequest();
        request.setRun(run);
        request.setSessionId(runId);
        request.setUserId(actor);
        request.setExecutionMode(ChatExecutionMode.PLAN);
        request.setEnableTools(false);
        request.setHistory(List.of(new UserMessage(input)));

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
            throw BusinessException.coded(502, purpose == OrchestratorEngine.Explanation.SCRIPT
                    ? "SCRIPT_GENERATION_FAILED" : "CHANNEL_INVALID_ANSWER");
        }
        revalidate.run();
        return purpose == OrchestratorEngine.Explanation.SCRIPT ? run.response() : run.response().strip();
    }
}
