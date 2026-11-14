package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.model.FixedModelConfiguration;
import com.easyshell.server.ai.team.model.FixedModelConfigurationDigest;
import com.easyshell.server.ai.team.model.TeamModelAdapter;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Private snapshot request; configuration canonicalization belongs exclusively to the model package. */
public record FixedModelRequest(String configurationRef, FixedModelConfiguration configuration,
        String serverRolePrompt, List<TeamModelAdapter.Turn> history, int maxOutputTokens, Duration timeout) {
    public FixedModelRequest {
        Objects.requireNonNull(configurationRef); Objects.requireNonNull(configuration);
        Objects.requireNonNull(serverRolePrompt); history = List.copyOf(history);
        FixedModelConfigurationDigest.requireValid(configuration);
        if (maxOutputTokens != configuration.maxOutputTokens() || timeout == null
                || timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("INVALID_FIXED_REQUEST");
    }
    public TeamModelAdapter.Request toAdapterRequest() {
        return new TeamModelAdapter.Request(configuration, serverRolePrompt, history,
                new TeamModelAdapter.Limits(100, 64_000, 32_000, timeout));
    }
}
