package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.service.ModelOutboundPolicy;
import com.easyshell.server.model.vo.SettingDefinitionVO;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.*;

/** Exact storage-key ownership and validation; sensitivity heuristics are not write authority. */
public final class SettingCatalog {
    public static final Set<String> PROVIDERS = Set.of("openai", "anthropic", "ollama", "gemini", "github-copilot");
    public static final Map<String, List<String>> CHANNEL_KEYS = Map.of(
            "telegram", List.of("bot-token", "allowed-chat-ids"),
            "discord", List.of("bot-token", "guild-id", "allowed-channel-ids"),
            "dingtalk", List.of("mode", "webhook-url", "secret", "client-id", "client-secret", "push-targets"),
            "feishu", List.of("mode", "webhook-url", "secret", "app-id", "app-secret", "push-targets"),
            "slack", List.of("webhook-url", "bot-token"),
            "wechat-work", List.of("webhook-url"));
    private static final Set<String> CHANNEL_SECRETS = Set.of(
            "bot-token", "webhook-url", "secret", "client-id", "client-secret", "app-id", "app-secret");
    private static final Map<String, Entry> ENTRIES = new LinkedHashMap<>();
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Entry(SettingDefinitionVO definition, String fallback) { }

    static {
        live("server.external-url", "url", null, null, List.of(), "Server URL consumers", "NEXT_READ", "GENERIC");
        live("agent.heartbeat.interval", "integer", 1., 3600., List.of(), "Agent heartbeat", "AGENT_POLL_10_SECONDS", "GENERIC");
        readOnly("agent.metrics.interval", "integer", "60", "Metrics accompany heartbeat; separate interval is ignored", "NOT_APPLIED");
        readOnly("task.default.timeout", "integer", "600", "No consumer; task requests carry their own timeout", "NOT_APPLIED");
        readOnly("system.session.timeout", "integer", "3600", "No consumer; JWT expiry is deployment configuration", "NOT_APPLIED");
        live("ai.enabled", "boolean", null, null, List.of(), "Chat and embedding call admission", "NEXT_CALL_OR_SUBSCRIPTION", "GENERIC", "AI_CONFIG");
        live("ai.default.provider", "enum", null, null, sorted(PROVIDERS), "ChatModelFactory", "NEXT_MODEL_RESOLUTION", "GENERIC", "AI_CONFIG");
        live(ModelOutboundPolicy.ALLOWLIST_KEY, "string", null, null, List.of(),
                "ModelOutboundPolicy (private/reserved model endpoints only)", "NEXT_MODEL_RESOLUTION", "GENERIC");
        for (String provider : sorted(PROVIDERS)) {
            String prefix = "ai." + provider + ".";
            live(prefix + "model", "string", null, null, List.of(), "ChatModelFactory", "NEXT_MODEL_RESOLUTION_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
            live(prefix + "context-window", "integer", 1., 10_000_000., List.of(), "Chat context budgeting", "NEXT_READ", "GENERIC");
            live(prefix + "temperature", "number", 0., provider.equals("anthropic") ? 1. : 2., List.of(),
                    "ChatModelFactory (Copilot reasoning/Responses omit sampling)", "NEXT_MODEL_RESOLUTION_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
            live(prefix + "top-p", "number", 0., 1., List.of(),
                    "ChatModelFactory (Copilot reasoning/Responses omit sampling)", "NEXT_MODEL_RESOLUTION_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
            live(prefix + "max-tokens", "integer", 1., 1_000_000., List.of(), "ChatModelFactory", "NEXT_MODEL_RESOLUTION_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
            if (Set.of("openai", "anthropic", "gemini").contains(provider)) credential(prefix + "api-key", "AI_CONFIG", true);
            else readOnly(prefix + "api-key", "secret", "", "Provider does not use API keys", "NOT_APPLIED");
            if (Set.of("openai", "ollama", "gemini").contains(provider)) {
                live(prefix + "base-url", "url", null, null, List.of(), "Chat/embedding model factory", "NEXT_MODEL_RESOLUTION_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
            } else {
                readOnly(prefix + "base-url", "url", provider.equals("github-copilot") ? "https://api.githubcopilot.com" : "",
                        "Provider endpoint selected by SDK/auth service", "NOT_APPLIED");
            }
        }
        credential("ai.github-copilot.oauth-token", "COPILOT_AUTH", true);
        live("ai.memory.embedding-provider", "enum", null, null, List.of("openai", "dashscope", "aliyun", "qwen", "ollama", "gemini"),
                "EmbeddingModelFactory", "NEXT_MODEL_RESOLUTION_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
        live("ai.memory.embedding-model", "string", null, null, List.of(), "EmbeddingModelFactory", "NEXT_MODEL_RESOLUTION_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
        readOnly("ai.memory.embedding-api-key", "secret", "", "Embedding uses provider API key", "NOT_APPLIED");
        readOnly("ai.memory.embedding-base-url", "url", "", "Embedding uses provider base URL", "NOT_APPLIED");
        readOnly("ai.memory.sop-enabled", "boolean", "true", "Runtime uses ai.sop.enabled", "NOT_APPLIED");
        readOnly("ai.orchestrator.system-prompt-override", "string", "", "No runtime consumer", "NOT_APPLIED");
        for (String key : List.of("max-consecutive-errors")) {
            live("ai.orchestrator." + key, "integer", 1., 1000., List.of(), "OrchestratorEngine runtime limits", "NEXT_EXECUTION_READ", "GENERIC", "AI_CONFIG");
        }
        live("ai.memory.enabled", "boolean", null, null, List.of(),
                "MemoryRetriever/SessionSummarizer runtime checks; memory beans also deployment-conditioned",
                "NEXT_READ_RUNTIME_ONLY_DEPLOYMENT_BEANS_UNCHANGED", "GENERIC", "AI_CONFIG");
        for (var channel : CHANNEL_KEYS.entrySet()) {
            String prefix = "ai.channel." + channel.getKey() + ".";
            live(prefix + "enabled", "boolean", null, null, List.of(), "ChannelMessageRouter", "CHANNEL_REFRESH_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
            for (String key : channel.getValue()) {
                if (CHANNEL_SECRETS.contains(key)) credential(prefix + key, "AI_CONFIG", true);
                else live(prefix + key, key.equals("mode") ? "enum" : "string", null, null,
                        key.equals("mode") ? List.of("webhook", "stream") : List.of(), "Channel configuration", "CHANNEL_REFRESH_AFTER_COMMIT", "GENERIC", "AI_CONFIG");
            }
            readOnly(prefix + "provider", "string", "", "No runtime consumer", "NOT_APPLIED");
            readOnly(prefix + "model", "string", "", "No runtime consumer", "NOT_APPLIED");
        }
        readOnly("ai.channel.context-mode", "string", "persistent", "No runtime consumer", "NOT_APPLIED");
        readOnly("ai.channel.session-timeout", "integer", "30", "No runtime consumer", "NOT_APPLIED");
        readOnly("ai.channel.default-provider", "string", "", "No runtime consumer", "NOT_APPLIED");
        readOnly("ai.channel.default-model", "string", "", "No runtime consumer", "NOT_APPLIED");
        integers("ai.context.", Map.of("tool-result-max-length", 3000));
        live("ai.context.chars-per-token", "number", 0.1, 100., List.of(), "TokenEstimator", "NEXT_READ", "GENERIC");
        live("ai.context.response-reserve-ratio", "number", 0.01, 0.9, List.of(), "Chat context budgeting", "NEXT_READ", "GENERIC");
        live("ai.compaction.enabled", "boolean", null, null, List.of(),
                "ChatContextCompactionService master switch", "NEXT_READ", "GENERIC");
        live("ai.compaction.auto", "boolean", null, null, List.of(),
                "ChatContextCompactionService automatic trigger", "NEXT_READ", "GENERIC");
        live("ai.compaction.keep-tokens", "integer", 1_000., 10_000_000., List.of(),
                "ChatContextCompactionService retained raw context", "NEXT_READ", "GENERIC");
        live("ai.compaction.stale-minutes", "integer", 1., 1_440., List.of(),
                "ChatContextCompactionService stale RUNNING checkpoint timeout", "NEXT_READ", "GENERIC");
        live("ai.compaction.failure-cooldown-minutes", "integer", 0., 1_440., List.of(),
                "ChatContextCompactionService automatic retry cooldown after failure", "NEXT_READ", "GENERIC");
        live("ai.compaction.buffer", "string", null, null, List.of(),
                "ChatContextCompactionService context ceiling (percent or tokens)", "NEXT_READ", "GENERIC");
        live("ai.compaction.provider", "string", null, null, List.of(),
                "ChatContextCompactionService optional summary provider", "NEXT_MODEL_RESOLUTION", "GENERIC");
        live("ai.compaction.model", "string", null, null, List.of(),
                "ChatContextCompactionService optional summary model", "NEXT_MODEL_RESOLUTION", "GENERIC");
        live("ai.compaction.summary-input-max-chars", "integer", 4_000., 1_000_000., List.of(),
                "ChatContextCompactionService summary transcript budget", "NEXT_READ", "GENERIC");
        live("ai.compaction.summary-message-max-chars", "integer", 500., 100_000., List.of(),
                "ChatContextCompactionService per-message summary cap", "NEXT_READ", "GENERIC");
        integers("ai.tool.", Map.of("output-max-lines", 50));
        integers("ai.planning.", Map.of("min-message-length", 20));
        integers("ai.plan.", Map.of("max-step-retries", 2, "confirmation-timeout", 300));
        live("ai.plan.max-parallel-tasks", "integer", 1., 100., List.of(), "PlanExecutor constructor", "SERVER_RESTART", "GENERIC");
        for (String key : List.of("ai.planning.enabled", "ai.plan.summary-enabled", "ai.plan.synthesis-enabled", "ai.review.enabled", "ai.review.always", "ai.sop.enabled", "ai.iteration.persistence.enabled")) {
            live(key, "boolean", null, null, List.of(), "Agentic runtime consumer", "NEXT_EXECUTION_READ", "GENERIC");
        }
        live("ai.plan.failure-strategy", "enum", null, null, List.of("ask_user", "retry", "skip", "abort"), "PlanExecutor", "NEXT_EXECUTION_READ", "GENERIC");
        live("ai.agent.background-pool-size", "integer", 1., 100., List.of(), "BackgroundTaskManager constructor", "SERVER_RESTART", "GENERIC");
        live("ai.agent.task-timeout-sec", "integer", 1., 86400., List.of(), "BackgroundTaskManager constructor", "SERVER_RESTART", "GENERIC");
        for (String key : List.of("ai.planning.confirmation-required-risk", "ai.plan.parallel-timeout-sec", "ai.iteration.persistence.retention-days")) {
            readOnly(key, "string", "", "No verified live consumer", "NOT_APPLIED");
        }
        integers("ai.iteration.persistence.", Map.of("max-per-session", 500));
        integers("ai.dag.", Map.of("step-timeout-sec", 300, "checkpoint-timeout-sec", 600));
        live("ai.dag.max-concurrent-steps", "integer", 1., 100., List.of(), "DagExecutor constructor", "SERVER_RESTART", "GENERIC");
        readOnly("ai.dag.enabled", "boolean", "true", "No verified runtime consumer", "NOT_APPLIED");
        readOnly("ai.memory.max-results", "integer", "5", "Runtime uses ai.memory.retrieval-top-k", "NOT_APPLIED");
        live("ai.memory.retrieval-top-k", "integer", 1., 100., List.of(), "MemoryRetriever runtime retrieval", "NEXT_READ", "GENERIC");
        for (String key : List.of("ai.adaptive.enabled", "ai.adaptive.classifier-use-llm")) {
            live(key, "boolean", null, null, List.of(), "Adaptive classifier/prompt/tool selection", "NEXT_READ", "GENERIC");
        }
        for (String key : List.of("ai.memory.similarity-threshold", "ai.memory.token-budget-ratio", "ai.sop.confidence-threshold")) {
            live(key, "number", 0., 1., List.of(), "Memory/SOP retrieval", "NEXT_READ", "GENERIC");
        }
        live("ai.memory.vector-store-path", "string", null, null, List.of(), "MemoryVectorStoreConfig initialization", "SERVER_RESTART", "GENERIC");
        live("ai.sop.extraction-cron", "cron", null, null, List.of(), "SopExtractor scheduled annotation", "SERVER_RESTART", "GENERIC");
        integers("ai.sop.", Map.of("min-success-count", 3));
        for (String key : List.of("banned-commands", "high-commands", "low-commands", "low-compound-commands")) {
            live("ai.risk." + key, "string-array", null, null, List.of(), "Existing CommandRiskEngine", "NEXT_READ", "GENERIC", "AI_RISK");
        }
    }

    private SettingCatalog() { }

    private static List<String> sorted(Set<String> values) { return values.stream().sorted().toList(); }
    private static void live(String key, String type, Double min, Double max, List<String> choices,
                             String consumer, String timing, String... surfaces) {
        var definition = new SettingDefinitionVO(key, type, min, max, choices, consumer, timing,
                "SUPPORTED", List.of(surfaces), false, applicability(key), null, null, null, null,
                null, null, List.of(), null);
        ENTRIES.put(key, new Entry(present(definition), null));
    }
    private static void credential(String key, String surface, boolean supported) {
        var definition = new SettingDefinitionVO(key, "secret", null, null, List.of(),
                "Dedicated encrypted credential owner", "NEXT_MODEL_OR_CHANNEL_REFRESH_AFTER_COMMIT",
                supported ? "SUPPORTED" : "UNSUPPORTED", List.of(surface), true, null, null, null, null,
                null, null, null, List.of(), null);
        ENTRIES.put(key, new Entry(present(definition), ""));
    }
    private static void readOnly(String key, String type, String fallback, String reason, String timing) {
        var definition = new SettingDefinitionVO(key, type, null, null, List.of(), reason, timing,
                "UNSUPPORTED", List.of(), type.equals("secret"), null, null, null, null,
                null, null, null, List.of(), null);
        ENTRIES.put(key, new Entry(present(definition), fallback));
    }
    private static SettingDefinitionVO present(SettingDefinitionVO definition) {
        return definition.withPresentation(SettingPresentation.of(definition.key(), definition.type(),
                definition.supportStatus(), definition.secret()));
    }
    private static SettingDefinitionVO.Applicability applicability(String key) {
        if (!Set.of("ai.github-copilot.temperature", "ai.github-copilot.top-p").contains(key)) return null;
        return com.easyshell.server.ai.service.ChatModelFactory.copilotSamplingApplicability();
    }
    private static void integers(String prefix, Map<String, Integer> defaults) {
        defaults.forEach((key, ignored) -> live(prefix + key, "integer", key.equals("max-step-retries") ? 0. : 1., 1_000_000., List.of(),
                "Agentic runtime consumer", "NEXT_EXECUTION_READ", "GENERIC"));
    }

    public static List<SettingDefinitionVO> definitions() { return ENTRIES.values().stream().map(Entry::definition).toList(); }
    public static SettingDefinitionVO definition(String key) { return require(key).definition(); }
    public static boolean known(String key) { return ENTRIES.containsKey(key); }
    public static boolean readOnly(String key) { return require(key).definition().writeSurfaces().isEmpty(); }
    public static boolean secret(String key) { return known(key) && definition(key).secret(); }

    /** Client forms canonicalize absent fields to empty strings/defaults; no read-only write results. */
    public static void validateReadOnlyEcho(String key, String value, String stored) {
        Entry entry = require(key);
        if ((stored == null || stored.isBlank()) && canonical(value).isEmpty()) return;
        String effective = stored == null || stored.isBlank() ? entry.fallback() : stored;
        if (!canonical(value).equals(canonical(effective))) fail(key, "is read-only; attempted change is not supported");
    }

    public static void requireGenericWrite(String key, String value) {
        var definition = require(key).definition();
        if (!definition.writeSurfaces().contains("GENERIC")) fail(key, "is read-only here; use its dedicated configuration owner");
        if (value != null) validate(key, value);
    }

    /** Read-only fields echoed by existing full forms may be unchanged, but never written. */
    public static void validateDedicated(String key, String value, String stored) {
        Entry entry = require(key);
        if (!entry.definition().writeSurfaces().contains("AI_CONFIG")) {
            if (entry.definition().secret() && "***".equals(value) && stored != null && !stored.isBlank()) return;
            validateReadOnlyEcho(key, value, stored);
            return;
        }
        if (entry.definition().secret()) {
            if ("***".equals(value) && (stored == null || stored.isBlank())) fail(key, "masked placeholder has no existing credential");
            return;
        }
        validate(key, value);
    }

    private static String canonical(String value) {
        if (value == null || value.isBlank()) return "";
        try { return new java.math.BigDecimal(value).stripTrailingZeros().toPlainString(); }
        catch (NumberFormatException ignored) { return value; }
    }
    private static Entry require(String key) {
        Entry entry = ENTRIES.get(key);
        if (entry == null) fail(key, "is not a supported setting");
        return entry;
    }
    public static void validate(String key, String value) {
        var d = require(key).definition();
        if (value == null) return;
        if (value.length() > 65535) fail(key, "is too long");
        try {
            switch (d.type()) {
                case "boolean" -> { if (!value.equals("true") && !value.equals("false")) fail(key, "must be true or false"); }
                case "integer", "number" -> {
                    double number = d.type().equals("integer") ? Long.parseLong(value) : Double.parseDouble(value);
                    if (!Double.isFinite(number) || (d.minimum() != null && number < d.minimum())
                            || (d.maximum() != null && number > d.maximum())) fail(key, "is outside its supported range");
                }
                case "enum" -> { if (!d.allowedValues().contains(value)) fail(key, "has an unsupported choice"); }
                case "url" -> {
                    if (!value.isBlank()) {
                        URI uri = URI.create(value);
                        if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) fail(key, "must be an absolute HTTP(S) URL without user info");
                    }
                }
                case "string-array" -> {
                    var array = JSON.readTree(value);
                    if (!array.isArray()) fail(key, "must be a JSON string array");
                    for (var item : array) if (!item.isTextual()) fail(key, "must be a JSON string array");
                }
                case "string" -> {
                    if (ModelOutboundPolicy.ALLOWLIST_KEY.equals(d.key())) {
                        try {
                            ModelOutboundPolicy.validateAllowlist(value);
                        } catch (IllegalArgumentException invalid) {
                            fail(key, invalid.getMessage());
                        }
                    }
                    if (d.key().equals("ai.compaction.buffer")) {
                        if (!value.matches("\\d{1,7}%?")) fail(key, "must be a token count or a percentage such as 15%");
                        int amount = Integer.parseInt(value.replace("%", ""));
                        if (amount <= 0 || (value.endsWith("%") && amount > 100)) fail(key, "must be a positive reserve within 100%");
                    }
                    if (d.key().equals("ai.memory.vector-store-path") && value.isBlank()) {
                        fail(key, "must not be empty");
                    }
                }
                case "cron" -> org.springframework.scheduling.support.CronExpression.parse(value);
                default -> { }
            }
        } catch (BusinessException e) { throw e; }
        catch (Exception e) { fail(key, "has an invalid " + d.type() + " value"); }
    }
    public static void fail(String key, String message) { throw new BusinessException(400, key + ": " + message); }
}
