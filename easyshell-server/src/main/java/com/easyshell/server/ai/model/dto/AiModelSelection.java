package com.easyshell.server.ai.model.dto;

import com.easyshell.server.common.exception.BusinessException;

import java.util.Map;
import java.util.Set;

/** A blank selection delegates to the existing model resolver. Never snapshot credentials. */
public record AiModelSelection(String provider, String model, String reasoningEffort) {
    public AiModelSelection {
        provider = optional(provider, 128, "PROVIDER_INVALID");
        model = optional(model, 256, "MODEL_INVALID");
        reasoningEffort = effort(reasoningEffort);
        if ((provider == null) != (model == null) || "default".equals(provider)) {
            throw new BusinessException(400, "MODEL_INVALID");
        }
    }

    public static String effort(String value) {
        String normalized = optional(value, 16, "REASONING_EFFORT_INVALID");
        if (normalized != null && !Set.of("low", "medium", "high").contains(normalized)) {
            throw new BusinessException(400, "REASONING_EFFORT_INVALID");
        }
        return normalized;
    }

    public void addOverridesTo(Map<String, Object> snapshot) {
        if (provider != null) {
            snapshot.put("provider", provider);
            snapshot.put("model", model);
        }
        if (reasoningEffort != null) snapshot.put("reasoningEffort", reasoningEffort);
    }

    private static String optional(String value, int limit, String error) {
        if (value == null || value.isBlank()) return null;
        String text = value.trim();
        if (text.length() > limit || text.chars().anyMatch(Character::isISOControl)) {
            throw new BusinessException(400, error);
        }
        return text;
    }
}
