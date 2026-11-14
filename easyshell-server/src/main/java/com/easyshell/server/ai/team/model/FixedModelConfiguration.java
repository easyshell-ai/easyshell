package com.easyshell.server.ai.team.model;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/**
 * Server-only immutable snapshot. Digest uses FixedModelConfigurationDigest exclusively.
 * readTimeout configures HTTP request reading and adapter decoded-response chunk idleness;
 * it is not a raw byte/SSE-comment idle timer. overallTimeout independently caps total waiting.
 * maxAttempts=1 disables application retries; it is not a universal transport replay guarantee.
 */
public record FixedModelConfiguration(String provider, String model, String baseUrl, String chatCompletionsPath,
                                      Double temperature, Double topP, Duration connectTimeout, Duration readTimeout,
                                      Duration overallTimeout, int maxAttempts, int maxOutputTokens,
                                      CredentialReference credential, String configurationDigest) {
    public FixedModelConfiguration {
        Objects.requireNonNull(credential);
        if (!"openai".equals(provider) || model == null || model.isBlank() || model.length() > 128
                || !model.equals(model.trim()) || com.easyshell.server.ai.service.ChatModelFactory.requiresResponsesApi(model)
                || com.easyshell.server.ai.service.ChatModelFactory.isCopilotReasoningModel(model)) {
            throw new IllegalArgumentException("Unsupported fixed model");
        }
        URI uri = URI.create(baseUrl);
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || chatCompletionsPath == null || !chatCompletionsPath.startsWith("/")
                || chatCompletionsPath.startsWith("//") || chatCompletionsPath.contains("?")
                || !chatCompletionsPath.endsWith("/chat/completions")
                || chatCompletionsPath.contains("#") || chatCompletionsPath.contains(":")
                || !URI.create(chatCompletionsPath).normalize().toString().equals(chatCompletionsPath)) {
            throw new IllegalArgumentException("Invalid fixed endpoint");
        }
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0 || temperature > 2)
                || topP != null && (!Double.isFinite(topP) || topP <= 0 || topP > 1)
                || maxAttempts != 1 || maxOutputTokens < 1 || maxOutputTokens > 100_000) {
            throw new IllegalArgumentException("Unsupported fixed sampling or retry policy");
        }
        for (Duration timeout : new Duration[]{connectTimeout, readTimeout, overallTimeout}) {
            if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.toMillis() < 1
                    || timeout.compareTo(Duration.ofMinutes(5)) > 0) throw new IllegalArgumentException("Invalid fixed timeout");
        }
        if (configurationDigest == null || !configurationDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid configuration digest");
        }
    }
}
