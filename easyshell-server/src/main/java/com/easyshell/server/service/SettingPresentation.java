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

    private static final Map<String, String> DEFAULTS = Map.ofEntries(
            Map.entry("server.external-url", ""),
            Map.entry("agent.heartbeat.interval", "30"),
            Map.entry("agent.metrics.interval", "60"),
            Map.entry("task.default.timeout", "600"),
            Map.entry("system.session.timeout", "3600"),
            Map.entry("ai.enabled", "true"),
            Map.entry("ai.default.provider", "openai"),
            Map.entry("ai.model-outbound.allowlist", ""),
            Map.entry("ai.anthropic.model", "claude-sonnet-4-20250514"),
            Map.entry("ai.anthropic.context-window", "200000"),
            // ai.anthropic.temperature: provider/runtime default
            // ai.anthropic.top-p: provider/runtime default
            // ai.anthropic.max-tokens: provider/runtime default
            Map.entry("ai.anthropic.api-key", ""),
            // ai.anthropic.base-url: provider/runtime default
            Map.entry("ai.gemini.model", "gemini-2.0-flash"),
            Map.entry("ai.gemini.context-window", "1000000"),
            // ai.gemini.temperature: provider/runtime default
            // ai.gemini.top-p: provider/runtime default
            // ai.gemini.max-tokens: provider/runtime default
            Map.entry("ai.gemini.api-key", ""),
            Map.entry("ai.gemini.base-url", "https://generativelanguage.googleapis.com/v1beta/openai/"),
            Map.entry("ai.github-copilot.model", "gpt-4o"),
            Map.entry("ai.github-copilot.context-window", "128000"),
            // ai.github-copilot.temperature: provider/runtime default
            // ai.github-copilot.top-p: provider/runtime default
            // ai.github-copilot.max-tokens: provider/runtime default
            // ai.github-copilot.api-key: provider/runtime default
            Map.entry("ai.github-copilot.base-url", "https://api.githubcopilot.com"),
            Map.entry("ai.ollama.model", "llama3"),
            Map.entry("ai.ollama.context-window", "8000"),
            // ai.ollama.temperature: provider/runtime default
            // ai.ollama.top-p: provider/runtime default
            // ai.ollama.max-tokens: provider/runtime default
            // ai.ollama.api-key: provider/runtime default
            Map.entry("ai.ollama.base-url", "http://localhost:11434"),
            Map.entry("ai.openai.model", "gpt-4o"),
            Map.entry("ai.openai.context-window", "128000"),
            // ai.openai.temperature: provider/runtime default
            // ai.openai.top-p: provider/runtime default
            // ai.openai.max-tokens: provider/runtime default
            Map.entry("ai.openai.api-key", ""),
            Map.entry("ai.openai.base-url", "https://api.openai.com"),
            Map.entry("ai.github-copilot.oauth-token", ""),
            Map.entry("ai.memory.embedding-provider", "openai"),
            Map.entry("ai.memory.embedding-model", "text-embedding-3-small"),
            // ai.memory.embedding-api-key: provider/runtime default
            // ai.memory.embedding-base-url: provider/runtime default
            Map.entry("ai.memory.sop-enabled", "false"),
            // ai.orchestrator.system-prompt-override: provider/runtime default
            Map.entry("ai.orchestrator.max-consecutive-errors", "3"),
            Map.entry("ai.memory.enabled", "true"),
            Map.entry("ai.channel.telegram.enabled", "false"),
            Map.entry("ai.channel.telegram.bot-token", ""),
            Map.entry("ai.channel.telegram.allowed-chat-ids", ""),
            Map.entry("ai.channel.telegram.provider", ""),
            Map.entry("ai.channel.telegram.model", ""),
            Map.entry("ai.channel.feishu.enabled", "false"),
            Map.entry("ai.channel.feishu.mode", "webhook"),
            Map.entry("ai.channel.feishu.webhook-url", ""),
            Map.entry("ai.channel.feishu.secret", ""),
            Map.entry("ai.channel.feishu.app-id", ""),
            Map.entry("ai.channel.feishu.app-secret", ""),
            Map.entry("ai.channel.feishu.push-targets", ""),
            Map.entry("ai.channel.feishu.provider", ""),
            Map.entry("ai.channel.feishu.model", ""),
            Map.entry("ai.channel.discord.enabled", "false"),
            Map.entry("ai.channel.discord.bot-token", ""),
            Map.entry("ai.channel.discord.guild-id", ""),
            Map.entry("ai.channel.discord.allowed-channel-ids", ""),
            Map.entry("ai.channel.discord.provider", ""),
            Map.entry("ai.channel.discord.model", ""),
            Map.entry("ai.channel.wechat-work.enabled", "false"),
            Map.entry("ai.channel.wechat-work.webhook-url", ""),
            Map.entry("ai.channel.wechat-work.provider", ""),
            Map.entry("ai.channel.wechat-work.model", ""),
            Map.entry("ai.channel.slack.enabled", "false"),
            Map.entry("ai.channel.slack.webhook-url", ""),
            Map.entry("ai.channel.slack.bot-token", ""),
            Map.entry("ai.channel.slack.provider", ""),
            Map.entry("ai.channel.slack.model", ""),
            Map.entry("ai.channel.dingtalk.enabled", "false"),
            Map.entry("ai.channel.dingtalk.mode", "webhook"),
            Map.entry("ai.channel.dingtalk.webhook-url", ""),
            Map.entry("ai.channel.dingtalk.secret", ""),
            Map.entry("ai.channel.dingtalk.client-id", ""),
            Map.entry("ai.channel.dingtalk.client-secret", ""),
            Map.entry("ai.channel.dingtalk.push-targets", ""),
            Map.entry("ai.channel.dingtalk.provider", ""),
            Map.entry("ai.channel.dingtalk.model", ""),
            Map.entry("ai.channel.context-mode", "persistent"),
            Map.entry("ai.channel.session-timeout", "30"),
            Map.entry("ai.channel.default-provider", ""),
            Map.entry("ai.channel.default-model", ""),
            Map.entry("ai.context.tool-result-max-length", "3000"),
            Map.entry("ai.context.chars-per-token", "3.0"),
            Map.entry("ai.context.response-reserve-ratio", "0.3"),
            Map.entry("ai.compaction.enabled", "true"),
            Map.entry("ai.compaction.auto", "true"),
            Map.entry("ai.compaction.keep-tokens", "15000"),
            Map.entry("ai.compaction.stale-minutes", "10"),
            Map.entry("ai.compaction.failure-cooldown-minutes", "10"),
            Map.entry("ai.compaction.buffer", "15%"),
            Map.entry("ai.compaction.provider", ""),
            Map.entry("ai.compaction.model", ""),
            Map.entry("ai.compaction.summary-input-max-chars", "48000"),
            Map.entry("ai.compaction.summary-message-max-chars", "4000"),
            Map.entry("ai.tool.output-max-lines", "200"),
            Map.entry("ai.planning.min-message-length", "20"),
            Map.entry("ai.plan.confirmation-timeout", "300"),
            Map.entry("ai.plan.max-step-retries", "2"),
            Map.entry("ai.plan.max-parallel-tasks", "5"),
            Map.entry("ai.planning.enabled", "true"),
            Map.entry("ai.plan.summary-enabled", "true"),
            Map.entry("ai.plan.synthesis-enabled", "true"),
            Map.entry("ai.review.enabled", "true"),
            Map.entry("ai.review.always", "false"),
            Map.entry("ai.sop.enabled", "true"),
            Map.entry("ai.iteration.persistence.enabled", "true"),
            Map.entry("ai.plan.failure-strategy", "ask_user"),
            Map.entry("ai.agent.background-pool-size", "5"),
            Map.entry("ai.agent.task-timeout-sec", "120"),
            Map.entry("ai.planning.confirmation-required-risk", "MEDIUM"),
            Map.entry("ai.plan.parallel-timeout-sec", "300"),
            Map.entry("ai.iteration.persistence.retention-days", "30"),
            Map.entry("ai.iteration.persistence.max-per-session", "500"),
            Map.entry("ai.dag.step-timeout-sec", "300"),
            Map.entry("ai.dag.checkpoint-timeout-sec", "600"),
            Map.entry("ai.dag.max-concurrent-steps", "5"),
            Map.entry("ai.dag.enabled", "true"),
            Map.entry("ai.memory.max-results", "5"),
            Map.entry("ai.memory.retrieval-top-k", "5"),
            Map.entry("ai.adaptive.enabled", "true"),
            Map.entry("ai.adaptive.classifier-use-llm", "false"),
            Map.entry("ai.memory.similarity-threshold", "0.7"),
            Map.entry("ai.memory.token-budget-ratio", "0.15"),
            Map.entry("ai.sop.confidence-threshold", "0.7"),
            Map.entry("ai.memory.vector-store-path", "data/memory-vectors.json"),
            Map.entry("ai.sop.extraction-cron", "0 0 3 * * ?"),
            Map.entry("ai.sop.min-success-count", "3"),
            Map.entry("ai.risk.banned-commands", "[]"),
            Map.entry("ai.risk.high-commands", "[]"),
            Map.entry("ai.risk.low-commands", "[]"),
            Map.entry("ai.risk.low-compound-commands", "[]")
    );

    private static final Set<String> ADVANCED_PREFIXES = Set.of(
            "ai.orchestrator.", "ai.context.", "ai.tool.", "ai.planning.", "ai.plan.",
            "ai.iteration.", "ai.dag.", "ai.adaptive.", "ai.memory.", "ai.sop.", "ai.agent.");

    /** Core compaction controls; recovery and summarizer internals stay backend-only. */
    private static final Set<String> COMPACTION_EDITORS = Set.of(
            "ai.compaction.enabled", "ai.compaction.auto",
            "ai.compaction.keep-tokens", "ai.compaction.buffer");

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
        // Memory and SOP behaviour is edited on the memory page, next to the data it affects.
        if (key.startsWith("ai.memory.") || key.startsWith("ai.sop.")) return "memory";
        if (key.startsWith("ai.")) {
            if (key.startsWith("ai.compaction.")
                    || key.startsWith("ai.orchestrator.") || key.startsWith("ai.context.")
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
        if (key.startsWith("ai.compaction.")) return "compaction";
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
        // Canonical model defaults live on AI providers. Legacy provider slots and the
        // legacy global default remain writable only on the compatibility page.
        if (key.equals("ai.default.provider")) return VISIBILITY_DIAGNOSTIC;
        for (String provider : SettingCatalog.PROVIDERS) {
            if (key.startsWith("ai." + provider + ".")) return VISIBILITY_DIAGNOSTIC;
        }
        // Canonical embedding defaults live on AI providers. The legacy keys remain
        // backend fallbacks for old installations and are not normal editors.
        if (key.startsWith("ai.memory.embedding-")) return VISIBILITY_DIAGNOSTIC;
        // Long-conversation compaction: expose the operator decisions, hide recovery
        // timing and summarizer budget internals.
        if (key.startsWith("ai.compaction.")) {
            return COMPACTION_EDITORS.contains(key) ? VISIBILITY_ADVANCED : VISIBILITY_DIAGNOSTIC;
        }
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
