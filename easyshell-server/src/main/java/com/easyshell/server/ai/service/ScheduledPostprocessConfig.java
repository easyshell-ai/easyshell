package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Immutable per-run analysis and outbound audience configuration. */
public record ScheduledPostprocessConfig(String name, String aiPrompt, String notifyStrategy,
                                         String notifyChannels, String notifyAiPrompt,
                                         String provider, String model, String reasoningEffort) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static String snapshot(AiScheduledTask task) {
        try {
            var value = JSON.writeValueAsString(new ScheduledPostprocessConfig(task.getName(), task.getAiPrompt(),
                    task.getNotifyStrategy(), task.getNotifyChannels(), task.getNotifyAiPrompt(),
                    task.getAiProvider(), task.getAiModel(), task.getReasoningEffort()));
            if (value.length() > 65536) throw new IllegalArgumentException("Postprocess configuration is too large");
            return value;
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("Invalid postprocess configuration", invalid);
        }
    }

}
