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

    public static AiScheduledTask restore(String value) {
        if (value == null || value.length() > 65536) throw new IllegalArgumentException("Postprocess snapshot unavailable");
        try {
            var config = JSON.readValue(value, ScheduledPostprocessConfig.class);
            var task = new AiScheduledTask();
            task.setName(config.name());
            task.setAiPrompt(config.aiPrompt());
            task.setNotifyStrategy(config.notifyStrategy());
            task.setNotifyChannels(config.notifyChannels());
            task.setNotifyAiPrompt(config.notifyAiPrompt());
            task.setAiProvider(config.provider());
            task.setAiModel(config.model());
            task.setReasoningEffort(config.reasoningEffort());
            return task;
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("Invalid postprocess snapshot", invalid);
        }
    }
}
