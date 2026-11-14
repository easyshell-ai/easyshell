package com.easyshell.server.ai.team.model;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * One blocking, tool-free coordinator model call; invoke from the caller's execution lane.
 * No persistence, sender identity, resource authority or execution scheduling is provided.
 * Each invocation owns a fresh run and seals it on exit. Cancellation requests publisher
 * disposal and tracks admitted local observers, not upstream/remote provider termination.
 * The timeout bounds publisher waiting, not an opaque provider factory that blocks before
 * returning its publisher. Such admitted synchronous work retains the run until actual exit.
 * Cancellation and generate() may themselves wait for an admitted observer; neither promises
 * immediate return. Quiescence must remain incomplete until that local observer actually exits.
 */
public interface TeamModelAdapter {
    ModelResult generate(Request request, OrchestrationRun run);

    enum Role { USER, ASSISTANT }
    record Turn(Role role, String text) {
        public Turn { Objects.requireNonNull(role); Objects.requireNonNull(text); }
    }

    /** serverRolePrompt must be resolved by trusted server code, never copied from model/client roles. */
    record Request(String provider, String model, String serverRolePrompt, List<Turn> history, Limits limits, int maxOutputTokens,
                   FixedModelConfiguration fixedConfiguration) {
        public Request(String provider, String model, String serverRolePrompt, List<Turn> history, Limits limits, int maxOutputTokens) {
            this(provider, model, serverRolePrompt, history, limits, maxOutputTokens, null);
        }
        /** Team runtime must use this constructor and a fixed-only adapter instance. */
        public Request(FixedModelConfiguration configuration, String serverRolePrompt, List<Turn> history, Limits limits) {
            this(configuration.provider(), configuration.model(), serverRolePrompt, history, limits,
                    configuration.maxOutputTokens(), configuration);
        }
        public Request(String provider, String model, String serverRolePrompt, List<Turn> history, Limits limits) {
            this(provider, model, serverRolePrompt, history, limits, 4096);
        }
        public Request {
            Objects.requireNonNull(serverRolePrompt);
            if (serverRolePrompt.isBlank()) throw new IllegalArgumentException("Server role prompt required");
            history = List.copyOf(history);
            Objects.requireNonNull(limits);
            if (maxOutputTokens < 1 || maxOutputTokens > 100_000) throw new IllegalArgumentException("Invalid output token limit");
            if (fixedConfiguration != null && (!Objects.equals(provider, fixedConfiguration.provider())
                    || !Objects.equals(model, fixedConfiguration.model()) || maxOutputTokens != fixedConfiguration.maxOutputTokens())) {
                throw new IllegalArgumentException("Fixed configuration conflicts with request");
            }
        }
    }

    record Limits(int maxTurns, int maxInputCharacters, int maxOutputCharacters, Duration timeout) {
        public Limits {
            if (maxTurns < 1 || maxTurns > 200 || maxInputCharacters < 1 || maxInputCharacters > 200_000
                    || maxOutputCharacters < 1 || maxOutputCharacters > 100_000 || timeout == null
                    || timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofMinutes(5)) > 0) {
                throw new IllegalArgumentException("Invalid team model limits");
            }
        }
        public static Limits defaults() { return new Limits(100, 64_000, 32_000, Duration.ofSeconds(60)); }
    }
}
