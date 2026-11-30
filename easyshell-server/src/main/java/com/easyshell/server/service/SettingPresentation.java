package com.easyshell.server.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Presentation-only metadata for a setting. Ownership is deliberately separate from
 * authorization: every supported setting has exactly one normal editor, while the same
 * account may read every page in the Lite edition.
 */
public final class SettingPresentation {
    public static final String VISIBILITY_NORMAL = "normal";
    public static final String VISIBILITY_ADVANCED = "advanced";
    public static final String VISIBILITY_DIAGNOSTIC = "diagnostic";

    private static final Set<String> PROVIDER_ADVANCED = Set.of(
            "temperature", "top-p", "max-tokens", "context-window");

    private static final Map<String, String> DEFAULTS = Map.ofEntries(
            Map.entry("server.external-url", ""),
            Map.entry("agent.heartbeat.interval", "30"),
            Map.entry("agent.metrics.interval", "60"),
            Map.entry("task.default.timeout", "600"),
            Map.entry("system.session.timeout", "3600"),
            Map.entry("ai.enabled", "false"),
            Map.entry("ai.default.provider", "openai"),
            Map.entry("ai.model-outbound.allowlist", ""),
            Map.entry("ai.orchestrator.max-consecutive-errors", "3"),
            Map.entry("ai.memory.enabled", "true"),
            Map.entry("ai.memory.embedding-provider", "openai"),
            Map.entry("ai.memory.embedding-model", "text-embedding-3-small"),
            Map.entry("ai.memory.retrieval-top-k", "5"),
            Map.entry("ai.memory.similarity-threshold", "0.7"),
            Map.entry("ai.memory.token-budget-ratio", "0.15"),
            Map.entry("ai.sop.enabled", "true"),
            Map.entry("ai.sop.confidence-threshold", "0.6"),
            Map.entry("ai.sop.min-success-count", "3"),
            Map.entry("ai.context.chars-per-token", "2.5"),
            Map.entry("ai.context.response-reserve-ratio", "0.2"),
            Map.entry("ai.plan.max-parallel-tasks", "3"),
            Map.entry("ai.plan.max-step-retries", "2"),
            Map.entry("ai.plan.confirmation-timeout", "300"),
            Map.entry("ai.agent.background-pool-size", "4"),
            Map.entry("ai.agent.task-timeout-sec", "1800")
    );

    private static final Set<String> ADVANCED_PREFIXES = Set.of(
            "ai.orchestrator.", "ai.context.", "ai.tool.", "ai.planning.", "ai.plan.",
            "ai.iteration.", "ai.dag.", "ai.adaptive.", "ai.memory.", "ai.sop.", "ai.agent.");

    private SettingPresentation() {
    }

    public record Meta(String ownerPage, String section, String visibility, String scope,
                       String labelKey, String descriptionKey, List<String> aliases, String defaultValue) {
    }

    public static Meta of(String key, String type, String supportStatus, boolean secret) {
        String owner = ownerPage(key);
        String section = section(key);
        String visibility = visibility(key, supportStatus);
        String scope = secret ? "secret" : key.startsWith("server.") ? "deployment" : "global";
        String labelKey = "config.label." + underscored(key);
        String descriptionKey = "config.desc." + underscored(key);
        String defaultValue = DEFAULTS.get(key);
        if (defaultValue == null) defaultValue = implicitDefault(key, type);
        List<String> aliases = aliases(key);
        return new Meta(owner, section, visibility, scope, labelKey, descriptionKey, aliases, defaultValue);
    }

    public static String ownerPage(String key) {
        if (key.startsWith("ai.channel.")) return "channels";
        if (key.startsWith("ai.risk.")) return "security";
        if (key.startsWith("ai.model-outbound.")) return "advanced";
        if (key.startsWith("ai.memory.embedding-")) return "advanced";
        if (key.startsWith("ai.memory.") || key.startsWith("ai.sop.")) return "advanced";
        if (key.startsWith("ai.")) {
            if (key.startsWith("ai.orchestrator.") || key.startsWith("ai.context.")
                    || key.startsWith("ai.tool.") || key.startsWith("ai.planning.")
                    || key.startsWith("ai.plan.") || key.startsWith("ai.iteration.")
                    || key.startsWith("ai.dag.") || key.startsWith("ai.adaptive.")
                    || key.startsWith("ai.agent.")) return "advanced";
            return "ai";
        }
        if (key.startsWith("agent.") || key.startsWith("server.")
                || key.startsWith("task.") || key.startsWith("system.")) return "system";
        return "advanced";
    }

    public static String section(String key) {
        if (key.startsWith("ai.channel.")) {
            String[] parts = key.split("\\.");
            return parts.length > 2 ? "channel:" + parts[2] : "channels";
        }
        if (key.startsWith("ai.risk.")) return "rules";
        if (key.startsWith("ai.model-outbound.")) return "runtime";
        if (key.startsWith("ai.memory.embedding-")) return "embedding";
        if (key.startsWith("ai.memory.")) return "memory";
        if (key.startsWith("ai.sop.")) return "sop";
        if (key.startsWith("ai.context.")) return "context";
        if (key.startsWith("ai.tool.")) return "tools";
        if (key.startsWith("ai.planning.") || key.startsWith("ai.plan.")
                || key.startsWith("ai.iteration.") || key.startsWith("ai.dag.")) return "orchestration";
        if (key.startsWith("ai.adaptive.")) return "adaptive";
        if (key.startsWith("ai.agent.")) return "agents-runtime";
        if (key.startsWith("ai.orchestrator.")) return "runtime";
        if (key.startsWith("ai.")) {
            for (String provider : SettingCatalog.PROVIDERS) {
                if (key.startsWith("ai." + provider + ".")) return "provider:" + provider;
            }
            return "defaults";
        }
        if (key.startsWith("agent.")) return "hosts";
        if (key.startsWith("server.")) return "deployment";
        if (key.startsWith("task.") || key.startsWith("system.")) return "runtime";
        return "misc";
    }

    public static String visibility(String key, String supportStatus) {
        if (!"SUPPORTED".equals(supportStatus)) return VISIBILITY_DIAGNOSTIC;
        if (key.equals("ai.github-copilot.oauth-token")) return VISIBILITY_DIAGNOSTIC;
        // Canonical embedding defaults live on AI providers. The legacy keys remain
        // backend fallbacks for old installations and are not normal editors.
        if (key.startsWith("ai.memory.embedding-")) return VISIBILITY_DIAGNOSTIC;
        // Technical budgeting details stay backend-supported; the normal editor exposes
        // only the operator-facing tool-result cap.
        if (key.equals("ai.context.chars-per-token")
                || key.equals("ai.context.response-reserve-ratio")) return VISIBILITY_DIAGNOSTIC;
        // Keep the planning editor to controls with a clear operator decision. Runtime
        // persistence, DAG, adaptive and review internals use their defaults.
        if (key.startsWith("ai.review.")
                || key.startsWith("ai.iteration.persistence.")
                || key.startsWith("ai.dag.")
                || key.startsWith("ai.agent.")
                || key.startsWith("ai.adaptive.")
                || key.equals("ai.planning.min-message-length")) return VISIBILITY_DIAGNOSTIC;
        if (ADVANCED_PREFIXES.stream().anyMatch(key::startsWith)) return VISIBILITY_ADVANCED;
        if (key.startsWith("ai.")) {
            for (String provider : SettingCatalog.PROVIDERS) {
                String prefix = "ai." + provider + ".";
                if (key.startsWith(prefix) && PROVIDER_ADVANCED.contains(key.substring(prefix.length()))) {
                    return VISIBILITY_ADVANCED;
                }
            }
        }
        return VISIBILITY_NORMAL;
    }

    public static String underscored(String key) {
        return key.toLowerCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }

    private static String implicitDefault(String key, String type) {
        if ("boolean".equals(type)) return "false";
        return null;
    }

    private static List<String> aliases(String key) {
        List<String> aliases = new ArrayList<>();
        aliases.add(key);
        String[] parts = key.split("\\.");
        if (parts.length > 1) aliases.add(parts[parts.length - 1].replace('-', ' '));
        if (key.startsWith("ai.memory.")) aliases.add("memory");
        if (key.startsWith("ai.sop.")) aliases.add("sop");
        if (key.startsWith("ai.channel.")) aliases.add("channel messaging notification");
        if (key.startsWith("ai.risk.")) aliases.add("risk security banned high low");
        if (key.contains("api-key") || key.contains("token") || key.contains("secret")) aliases.add("credential key token");
        return List.copyOf(aliases);
    }
}
