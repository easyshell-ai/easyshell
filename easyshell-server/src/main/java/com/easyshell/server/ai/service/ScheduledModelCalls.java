package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Analysis and notification decisions share a hard limit even if a provider ignores cancellation. */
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
            if (effort == null || defaults == null) return model.call(new Prompt(prompt));
            var options = ChatModelFactory.applyReasoning(defaults.mutate(), effort, false);
            return model.call(new Prompt(prompt, options));
        });
        try {
            return response.get(seconds, TimeUnit.SECONDS).getResult().getOutput().getText();
        } finally {
            response.cancel(true);
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
