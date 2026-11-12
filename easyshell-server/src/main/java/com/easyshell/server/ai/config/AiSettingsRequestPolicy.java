package com.easyshell.server.ai.config;

import com.easyshell.server.ai.model.dto.AiConfigSaveRequest;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.SettingCatalog;

import java.util.LinkedHashMap;
import java.util.Map;

/** Validates the complete form before any encryption, persistence or channel side effects. */
public final class AiSettingsRequestPolicy {
    private AiSettingsRequestPolicy() { }

    public static void validate(AiConfigSaveRequest request, SystemConfigRepository repository) {
        Map<String, String> values = new LinkedHashMap<>();
        put(values, "ai.enabled", request.getEnabled());
        put(values, "ai.default.provider", request.getDefaultProvider());
        if (request.getProviders() != null) request.getProviders().forEach((provider, config) -> {
            if (!SettingCatalog.PROVIDERS.contains(provider)) SettingCatalog.fail("providers." + provider, "unknown provider");
            if (config == null) SettingCatalog.fail("providers." + provider, "must be an object");
            String prefix = "ai." + provider + ".";
            put(values, prefix + "api-key", config.getApiKey());
            put(values, prefix + "base-url", config.getBaseUrl());
            put(values, prefix + "model", config.getModel());
            put(values, prefix + "temperature", config.getTemperature());
            put(values, prefix + "top-p", config.getTopP());
            put(values, prefix + "max-tokens", config.getMaxTokens());
        });
        if (request.getEmbedding() != null) {
            var config = request.getEmbedding();
            put(values, "ai.memory.embedding-provider", config.getProvider());
            put(values, "ai.memory.embedding-model", config.getModel());
            put(values, "ai.memory.embedding-api-key", config.getApiKey());
            put(values, "ai.memory.embedding-base-url", config.getBaseUrl());
        }
        if (request.getOrchestrator() != null) {
            var config = request.getOrchestrator();
            put(values, "ai.orchestrator.max-iterations", config.getMaxIterations());
            put(values, "ai.orchestrator.max-tool-calls", config.getMaxToolCalls());
            put(values, "ai.orchestrator.max-consecutive-errors", config.getMaxConsecutiveErrors());
            put(values, "ai.memory.sop-enabled", config.getSopEnabled());
            put(values, "ai.memory.enabled", config.getMemoryEnabled());
            put(values, "ai.orchestrator.system-prompt-override", config.getSystemPromptOverride());
        }
        if (request.getQuota() != null) {
            var config = request.getQuota();
            put(values, "ai.quota.daily-limit", config.getDailyLimit());
            put(values, "ai.quota.max-tokens", config.getMaxTokens());
            put(values, "ai.chat.timeout", config.getChatTimeout());
        }
        if (request.getChannelContext() != null) {
            var config = request.getChannelContext();
            put(values, "ai.channel.context-mode", config.getContextMode());
            put(values, "ai.channel.session-timeout", config.getSessionTimeout());
            put(values, "ai.channel.default-provider", config.getDefaultProvider());
            put(values, "ai.channel.default-model", config.getDefaultModel());
        }
        if (request.getChannels() != null) request.getChannels().forEach((channel, config) -> {
            if (!SettingCatalog.CHANNEL_KEYS.containsKey(channel)) SettingCatalog.fail("channels." + channel, "unknown channel");
            if (config == null) SettingCatalog.fail("channels." + channel, "must be an object");
            String prefix = "ai.channel." + channel + ".";
            put(values, prefix + "enabled", config.getEnabled());
            if (config.getSettings() != null) config.getSettings().forEach((key, value) -> {
                if (!SettingCatalog.CHANNEL_KEYS.get(channel).contains(key)) SettingCatalog.fail(prefix + key, "unknown channel setting");
                put(values, prefix + key, value);
            });
        });
        values.forEach((key, value) -> SettingCatalog.validateDedicated(key, value,
                repository.findByConfigKey(key).map(SystemConfig::getConfigValue).orElse(null)));
        if (request.getProviders() != null && request.getProviders().containsKey("github-copilot")) {
            var config = request.getProviders().get("github-copilot");
            String model = config.getModel() != null ? config.getModel() : repository.findByConfigKey("ai.github-copilot.model")
                    .map(SystemConfig::getConfigValue).orElse("gpt-4o");
            if (com.easyshell.server.ai.service.ChatModelFactory.requiresResponsesApi(model)
                    || com.easyshell.server.ai.service.ChatModelFactory.isCopilotReasoningModel(model)) {
                for (String option : java.util.List.of("temperature", "top-p")) {
                    String key = "ai.github-copilot." + option;
                    String incoming = values.get(key);
                    String stored = repository.findByConfigKey(key).map(SystemConfig::getConfigValue).orElse(null);
                    if (incoming != null && !numericEquals(incoming, stored)) {
                        SettingCatalog.fail(key, "sampling is not supported by the selected Copilot model");
                    }
                }
            }
        }
    }

    private static boolean numericEquals(String left, String right) {
        if (right == null || right.isBlank()) return left == null || left.isBlank();
        try { return new java.math.BigDecimal(left).compareTo(new java.math.BigDecimal(right)) == 0; }
        catch (NumberFormatException ignored) { return left.equals(right); }
    }

    private static void put(Map<String, String> values, String key, Object value) {
        if (value != null) values.put(key, value.toString());
    }
}
