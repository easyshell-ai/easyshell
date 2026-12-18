package com.easyshell.server.ai.config;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.SystemConfig;

import java.util.Locale;
import java.util.regex.Pattern;

/** Stored prompts are configuration data. Only the exact base key can override the shipped base. */
public final class PromptSettings {
    public static final String BASE = "ai.prompt.base";
    private static final String RETIRED = "ai.orchestrator.system-prompt-override";
    private static final String TASK = "ai.prompt.task.";
    private static final SensitiveDataFilter FILTER = new SensitiveDataFilter();
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)(?:authorization|cookie|x-api-key|x-auth-token)(?:\\s*+[:=]|[\"'\\\\])"
                    + "|://[^\\s/@?#]*+@|\\bBasic\\s+[a-z0-9+/]{8,}={0,2}");

    private PromptSettings() {}

    public static boolean activeBase(SystemConfig row) {
        return BASE.equals(row.getConfigKey()) && row.getConfigValue() != null && !row.getConfigValue().isBlank();
    }

    public static boolean archived(String key) {
        return RETIRED.equals(key) || key.startsWith(TASK);
    }

    public static boolean promptKey(String key) {
        String canonical = key.strip().toLowerCase(Locale.ROOT);
        return BASE.equals(canonical) || archived(canonical) || canonical.startsWith("ai.workspace.agent.");
    }

    public static String display(SystemConfig row) {
        return FILTER.isSensitiveField(row.getConfigKey()) ? "***" : safeText(row.getConfigValue());
    }

    /** Withhold the whole block for structured credentials, including folded or quoted headers. */
    public static String safeText(String value) {
        if (value == null || value.isBlank()) return value;
        String filtered = FILTER.filter(value);
        return PRIVATE.matcher(filtered).find() || !filtered.equals(value) && filtered.contains("***") ? "***" : filtered;
    }
}
