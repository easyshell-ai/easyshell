package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bound concurrent inspections even if a provider ignores cancellation. */
@Component
@RequiredArgsConstructor
final class ScheduledModelCalls {
    private final ChatModelFactory models;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                var thread = new Thread(task, "scheduled-analysis");
                thread.setDaemon(true);
                return thread;
            });

    String call(AiScheduledTask schedule, String prompt, int seconds)
            throws InterruptedException, ExecutionException, TimeoutException {
        var response = workers.submit(() -> {
            var model = models.getChatModel(schedule.getAiProvider(), schedule.getAiModel());
            var effort = schedule.getReasoningEffort();
            var defaults = model.getDefaultOptions();
            var options = effort == null || defaults == null ? null
                    : ChatModelFactory.applyReasoning(defaults.mutate(), effort, false);
            var instructions = new ClassPathResource("ai/prompts/internal/inspection.txt")
                    .getContentAsString(StandardCharsets.UTF_8).strip();
            var request = new Prompt(List.of(new SystemMessage(instructions), new UserMessage(prompt)), options);
            return TextOnlyModel.call(model, request);
        });
        try {
            return response.get(seconds, TimeUnit.SECONDS);
        } finally {
            response.cancel(true);
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
