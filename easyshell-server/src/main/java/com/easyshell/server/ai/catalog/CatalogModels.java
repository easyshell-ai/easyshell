package com.easyshell.server.ai.catalog;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ProviderConnectionService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Set;

/** Read saved configuration only. No model construction, credential tests or provider discovery. */
@Component
@RequiredArgsConstructor
class CatalogModels {
    private final ProviderConnectionService connections;
    private final SystemConfigRepository settings;
    private final SensitiveDataFilter filter;

    record Configuration(boolean enabled, boolean configured, String model, boolean embeddingConfigured) {}

    Configuration read(String provider, String model) {
        if ("false".equalsIgnoreCase(value("ai.enabled", ""))) {
            return new Configuration(false, false, null, false);
        }
        boolean embedding = embeddingConfigured();
        try {
            var saved = connections.resolveRuntime(provider, model);
            if (saved != null) {
                return new Configuration(true, "NONE".equals(saved.authType()) || present(saved.apiKey()),
                        display(saved.modelId()), embedding);
            }
            String alias = !present(provider) || "default".equals(provider)
                    ? value("ai.default.provider", "openai") : provider;
            if (Set.of("openai", "anthropic", "gemini", "ollama", "github-copilot").contains(alias)) {
                String configured = value("ai." + alias + ".model", null);
                // A legacy override is request text, not a verified model identifier.
                return new Configuration(true, legacyConfigured(alias),
                        present(model) && !model.equals(configured) ? null : display(configured), embedding);
            }
        } catch (BusinessException unavailable) {
            // A missing connection must not cause a fallback to a different provider.
        }
        return new Configuration(true, false, null, embedding);
    }

    private boolean embeddingConfigured() {
        try {
            var saved = connections.resolveEmbeddingRuntime(null, null);
            if (saved != null) return "NONE".equals(saved.authType()) || present(saved.apiKey());
            return switch (value("ai.memory.embedding-provider", "openai")) {
                case "openai", "dashscope", "aliyun", "qwen" -> legacyConfigured("openai");
                case "ollama" -> true;
                case "gemini" -> legacyConfigured("gemini");
                default -> false;
            };
        } catch (BusinessException unavailable) {
            return false;
        }
    }

    private boolean legacyConfigured(String alias) {
        return "ollama".equals(alias) || present(value("ai." + alias
                + ("github-copilot".equals(alias) ? ".oauth-token" : ".api-key"), null));
    }

    private String value(String key, String fallback) {
        return settings.findByConfigKey(key).map(SystemConfig::getConfigValue)
                .filter(CatalogModels::present).orElse(fallback);
    }

    private String display(String id) {
        return present(id) && id.length() <= 180 && id.matches("[\\w.:/+@-]+") && !id.contains("://")
                ? filter.filter(id) : null;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
