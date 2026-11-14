package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.runtime.TeamRuntimePolicy;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** One deployment snapshot, never a live view of legacy model defaults. Contains no secrets. */
public record TeamRuntimeSettings(FixedModelConfiguration model, Set<String> counterModels, String counterId,
        TeamRuntimePolicy.Options policy, String workerId, Duration lease, int scanLimit,
        int sessionBacklog, int userBacklog, int globalBacklog,
        Duration executionInterval, Duration maintenanceInterval, Duration shutdownWait,
        boolean consultationEnabled, com.easyshell.server.ai.team.execution.TeamConsultationPorts.Envelopes envelopes) {
    private static final String PREFIX = "easyshell.ai.team.execution.";

    public TeamRuntimeSettings { counterModels = Set.copyOf(counterModels); }

    static TeamRuntimeSettings read(Environment env) {
        try {
            if (!"openai".equals(required(env, "provider"))) throw new IllegalArgumentException();
            String model = required(env, "model");
            var mode = TeamBudgetMode.valueOf(env.getProperty(PREFIX + "budget-mode", "STRICT"));
            var allowed = mode == TeamBudgetMode.ACTUAL_USAGE ? Set.<String>of() : Arrays.stream(required(env, "counter-models").split(",", -1))
                    .map(String::trim).collect(Collectors.toUnmodifiableSet());
            if (allowed.contains("") || allowed.contains("default") || (mode == TeamBudgetMode.STRICT && !allowed.contains(model))
                    || "default".equalsIgnoreCase(model)) throw new IllegalArgumentException();
            var draft = new FixedModelConfiguration("openai", model, required(env, "base-url"),
                    required(env, "chat-completions-path"), null, null,
                    millis(env, "connect-timeout-ms", 10_000, 300_000),
                    millis(env, "read-timeout-ms", 30_000, 300_000),
                    millis(env, "overall-timeout-ms", 60_000, 300_000), 1,
                    number(env, "max-output-tokens", 4096, 1, 100_000),
                    new CredentialReference(required(env, "credential-reference"), required(env, "credential-version")),
                    "0".repeat(64));
            var fixed = new FixedModelConfiguration(draft.provider(), draft.model(), draft.baseUrl(),
                    draft.chatCompletionsPath(), draft.temperature(), draft.topP(), draft.connectTimeout(),
                    draft.readTimeout(), draft.overallTimeout(), draft.maxAttempts(), draft.maxOutputTokens(),
                    draft.credential(), FixedModelConfigurationDigest.compute(draft));
            int input = number(env, "max-input-tokens", 64_000, 1, 1_000_000);
            int root = number(env, "max-root-tokens", 100_000, 2, 2_000_000);
            if (mode == TeamBudgetMode.STRICT && (long) input + fixed.maxOutputTokens() > root) throw new IllegalArgumentException();
            boolean consultation = env.getProperty("easyshell.ai.team.consultation.enabled", Boolean.class, false);
            com.easyshell.server.ai.team.execution.TeamConsultationPorts.Envelopes envelopes = null;
            if (consultation) {
                envelopes = mode == TeamBudgetMode.ACTUAL_USAGE ? new com.easyshell.server.ai.team.execution.TeamConsultationPorts.Envelopes(0, 0, 0) : new com.easyshell.server.ai.team.execution.TeamConsultationPorts.Envelopes(
                        consultationLimit(env, "operations-tokens"), consultationLimit(env, "security-tokens"),
                        consultationLimit(env, "summary-tokens"));
                if (Math.addExact(Math.addExact(envelopes.resourceTokens(), envelopes.safetyTokens()),
                        envelopes.summaryTokens()) >= root) throw new IllegalArgumentException();
            }
            return new TeamRuntimeSettings(fixed, allowed, mode == TeamBudgetMode.ACTUAL_USAGE ? null : required(env, "counter-id"),
                    new TeamRuntimePolicy.Options(true, true, root, input, fixed.maxOutputTokens(), fixed.overallTimeout(), mode),
                    required(env, "worker-id"), millis(env, "lease-ms", 30_000, 300_000),
                    number(env, "scan-limit", 16, 1, 100),
                    number(env, "session-backlog", 16, 1, 1000),
                    number(env, "user-backlog", 64, 1, 10_000),
                    number(env, "global-backlog", 512, 1, 100_000),
                    millis(env, "execution-interval-ms", 1000, 60_000),
                    millis(env, "maintenance-interval-ms", 1000, 60_000),
                    millis(env, "shutdown-wait-ms", 5000, 30_000), consultation, envelopes);
        } catch (RuntimeException invalid) {
            // Property conversion exceptions may contain values: do not attach the cause.
            throw new IllegalStateException("TEAM_RUNTIME_CONFIGURATION_INVALID");
        }
    }

    private static long consultationLimit(Environment env, String key) {
        long value = Long.parseLong(env.getRequiredProperty("easyshell.ai.team.consultation." + key));
        if (value < 1 || value > 2_000_000) throw new IllegalArgumentException();
        return value;
    }

    private static String required(Environment env, String key) {
        String value = env.getProperty(PREFIX + key);
        if (value == null || value.isBlank() || !value.equals(value.trim())) throw new IllegalArgumentException();
        return value;
    }
    private static int number(Environment env, String key, int fallback, int min, int max) {
        int value = env.getProperty(PREFIX + key, Integer.class, fallback);
        if (value < min || value > max) throw new IllegalArgumentException();
        return value;
    }
    private static Duration millis(Environment env, String key, int fallback, int max) {
        return Duration.ofMillis(number(env, key, fallback, 1, max));
    }
}
