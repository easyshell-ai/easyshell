package com.easyshell.server.ai.team.model;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.Exceptions;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import static com.easyshell.server.ai.team.model.ModelResult.Status.*;

/** Deliberately not a bean; no tools, global runner, orchestration or ledger dependencies. */
public final class DefaultTeamModelAdapter implements TeamModelAdapter {
    private final ChatModelFactory models;
    private final SensitiveDataFilter filter;
    private final FixedModelFactory fixedModels;

    public DefaultTeamModelAdapter(ChatModelFactory models, SensitiveDataFilter filter) {
        this.models = Objects.requireNonNull(models);
        this.filter = Objects.requireNonNull(filter);
        this.fixedModels = null;
    }

    /** Production team runtime: legacy requests are rejected; there is no global factory fallback. */
    public DefaultTeamModelAdapter(FixedModelFactory models, SensitiveDataFilter filter) {
        this.models = null;
        this.fixedModels = Objects.requireNonNull(models);
        this.filter = Objects.requireNonNull(filter);
    }

    @Override public ModelResult generate(Request request, OrchestrationRun run) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(run);
        var maySent = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            if (run.isCancelled()) return ModelResult.empty(CANCELLED);
            return run.call(() -> execute(request, run, maySent));
        } catch (RuntimeException failure) {
            if (run.isCancelled()) return new ModelResult("", CANCELLED, ModelResult.Usage.UNKNOWN, maySent.get());
            run.fail();
            Throwable cause = Exceptions.unwrap(failure);
            for (Throwable current = cause; current != null; current = current.getCause()) {
                if (current instanceof Rejected rejected) return new ModelResult("", rejected.status, ModelResult.Usage.UNKNOWN, maySent.get());
                if (current instanceof TimeoutException) return new ModelResult("", TIMED_OUT, ModelResult.Usage.UNKNOWN, maySent.get());
            }
            // Never return or log raw exception text, provider bodies or partial model output.
            return new ModelResult("", FAILED, ModelResult.Usage.UNKNOWN, maySent.get());
        } finally { run.finishScheduling(); }
    }

    private ModelResult execute(Request request, OrchestrationRun run, java.util.concurrent.atomic.AtomicBoolean maySent) {
        List<Message> messages = new ArrayList<>();
        long input = request.serverRolePrompt().length();
        if (request.history().size() > request.limits().maxTurns()) throw new Rejected(BUDGET_EXCEEDED);
        messages.add(new SystemMessage(filter.filter(request.serverRolePrompt())));
        for (Turn turn : request.history()) {
            input += turn.text().length();
            if (input > request.limits().maxInputCharacters()) throw new Rejected(BUDGET_EXCEEDED);
            String text = filter.filter(turn.text());
            messages.add(turn.role() == Role.USER ? new UserMessage(text) : new AssistantMessage(text));
        }
        if (input > request.limits().maxInputCharacters()) throw new Rejected(BUDGET_EXCEEDED);
        if (request.fixedConfiguration() == null && models == null) throw new Rejected(FAILED);
        if (request.fixedConfiguration() != null && fixedModels == null) throw new Rejected(FAILED);
        String provider = request.provider();
        if (provider == null || provider.isBlank() || "default".equals(provider)) provider = models.getConfigValue("ai.default.provider", "openai");
        String modelName = request.model();
        if (modelName == null || modelName.isBlank()) modelName = models.getConfigValue("ai." + provider + ".model", "");
        if ("github-copilot".equals(provider) && ChatModelFactory.requiresResponsesApi(modelName)) throw new Rejected(FAILED);
        var model = request.fixedConfiguration() == null ? models.getChatModel(request.provider(), request.model())
                : fixedModels.create(request.fixedConfiguration());
        ToolCallingChatOptions options;
        String effectiveModel = request.fixedConfiguration() != null ? request.fixedConfiguration().model()
                : model.getDefaultOptions() == null ? modelName : model.getDefaultOptions().getModel();
        if (effectiveModel == null || effectiveModel.isBlank()) effectiveModel = modelName;
        if (("openai".equals(provider) || "github-copilot".equals(provider))
                && ChatModelFactory.isCopilotReasoningModel(effectiveModel)) {
            options = OpenAiChatOptions.builder().toolCallbacks(List.of()).toolNames(Set.of())
                    .internalToolExecutionEnabled(false).maxCompletionTokens(request.maxOutputTokens()).build();
        } else {
            options = ToolCallingChatOptions.builder().toolCallbacks(List.of()).toolNames(Set.of())
                    .internalToolExecutionEnabled(false).maxTokens(request.maxOutputTokens()).build();
        }
        StringBuilder output = new StringBuilder();
        var usage = new java.util.concurrent.atomic.AtomicReference<>(ModelResult.Usage.UNKNOWN);
        var truncated = new java.util.concurrent.atomic.AtomicBoolean();
        reactor.core.publisher.Flux<org.springframework.ai.chat.model.ChatResponse> responses = run.bind(() -> {
                    maySent.set(true);
                    return model.stream(new Prompt(messages, options));
                });
        // Fixed readTimeout is also a model-response chunk-idle deadline. Every decoded
        // response, including metadata-only responses, resets it; no synthetic heartbeat does.
        if (request.fixedConfiguration() != null) responses = responses.timeout(request.fixedConfiguration().readTimeout());
        responses.doOnNext(chunk -> {
                    if (run.isCancelled()) return;
                    run.call(() -> {
                        var observed = chunk.getMetadata() == null ? null : chunk.getMetadata().getUsage();
                        Object nativeUsage = observed == null ? null : observed.getNativeUsage();
                        if (observed != null && !(observed instanceof org.springframework.ai.chat.metadata.EmptyUsage)
                                && nativeUsage != null
                                && !(nativeUsage instanceof java.util.Map<?, ?> map && map.isEmpty())) {
                            try {
                                usage.set(new ModelResult.Usage(true, observed.getPromptTokens(), observed.getCompletionTokens(), observed.getTotalTokens()));
                            } catch (IllegalArgumentException invalid) { usage.set(ModelResult.Usage.UNKNOWN); }
                        }
                        if (chunk.getResults() != null && chunk.getResults().stream().anyMatch(generation ->
                                generation.getOutput() != null && generation.getOutput().hasToolCalls())) {
                            throw new Rejected(TOOL_REQUEST_REJECTED);
                        }
                        if (chunk.getResults() != null && chunk.getResults().stream().anyMatch(generation ->
                                generation.getMetadata() != null
                                        && "LENGTH".equalsIgnoreCase(generation.getMetadata().getFinishReason()))) {
                            truncated.set(true);
                        }
                        if (chunk.getResult() == null || chunk.getResult().getOutput() == null) return null;
                        var message = chunk.getResult().getOutput();
                        if (message.hasToolCalls()) throw new Rejected(TOOL_REQUEST_REJECTED);
                        String text = message.getText();
                        if (text != null) {
                            if ((long) output.length() + text.length() > request.limits().maxOutputCharacters()) {
                                throw new Rejected(BUDGET_EXCEEDED);
                            }
                            output.append(text);
                        }
                        return null;
                    });
                }).blockLast(request.fixedConfiguration() == null ? request.limits().timeout()
                        : request.limits().timeout().compareTo(request.fixedConfiguration().overallTimeout()) < 0
                        ? request.limits().timeout() : request.fixedConfiguration().overallTimeout());
        if (run.isCancelled()) return new ModelResult("", CANCELLED, ModelResult.Usage.UNKNOWN, maySent.get());
        if (truncated.get()) {
            ModelResult[] result = {new ModelResult("", CANCELLED, ModelResult.Usage.UNKNOWN, maySent.get())};
            run.accept(() -> result[0] = new ModelResult("", TRUNCATED, usage.get(), maySent.get()));
            return result[0];
        }
        String safe = filter.filter(output.toString());
        ModelResult[] result = {new ModelResult("", CANCELLED, ModelResult.Usage.UNKNOWN, maySent.get())};
        run.accept(() -> result[0] = new ModelResult(safe, SUCCESS, usage.get(), maySent.get()));
        return result[0];
    }

    private static final class Rejected extends RuntimeException {
        private final ModelResult.Status status;
        private Rejected(ModelResult.Status status) { super("Team model response rejected"); this.status = status; }
    }
}
