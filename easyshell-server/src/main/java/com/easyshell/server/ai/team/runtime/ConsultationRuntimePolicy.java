package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.service.ModelExecutionPolicy;
import java.util.Objects;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.require;

/** Single consultation switch layered on the existing central model policy. No automatic activation. */
public final class ConsultationRuntimePolicy implements com.easyshell.server.ai.team.service.ConsultationPolicy {
    private final ModelExecutionPolicy models;
    private final boolean consultationEnabled;
    public ConsultationRuntimePolicy(ModelExecutionPolicy models) { this(models, false); }
    public ConsultationRuntimePolicy(ModelExecutionPolicy models, boolean consultationEnabled) {
        this.models = Objects.requireNonNull(models); this.consultationEnabled = consultationEnabled;
    }
    public boolean enabled() { return models.enabled() && consultationEnabled; }
    public void requireEnabled() { require(enabled(), "TEAM_CONSULTATION_DISABLED"); }
}
