package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.AiTeamTopic;
import com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode;
import com.easyshell.server.ai.team.execution.TeamExecutionDependencies.Admission;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import java.time.Clock;
import java.util.Objects;

/** B3 state-service admission wrapper. Old policy remains unchanged for ROOT_ONLY.
 * Execution owns selecting requestedLimits=1 for SINGLE or 4 for ONE_ROUND_TWO_EXPERTS;
 * this callback has no session argument and must not use ThreadLocal/session guessing. */
public final class ConsultationAwareAdmission implements Admission {
    private final TeamRuntimePolicy model;
    private final ConsultationRuntimePolicy consultation;
    private final Clock clock;
    public ConsultationAwareAdmission(TeamRuntimePolicy model, ConsultationRuntimePolicy consultation, Clock clock) {
        this.model = Objects.requireNonNull(model); this.consultation = Objects.requireNonNull(consultation);
        this.clock = Objects.requireNonNull(clock);
    }
    @Override public void requireEnabled() { model.requireEnabled(); }
    @Override public Speaker requireCoordinator(AiChatSession session, AiTeamTopic topic, long actualUserId) {
        if (session != null && session.getRuntimeMode() == RuntimeMode.CONSULTATION_V1) consultation.requireEnabled();
        return model.requireCoordinator(session, topic, actualUserId);
    }
    @Override public BudgetLimits clamp(BudgetLimits requested) {
        if (requested.maxModelCalls() == 1) return model.clamp(requested);
        consultation.requireEnabled();
        TeamRuntimePolicy.require(requested.maxModelCalls() == 4, "INVALID_CONSULTATION_BUDGET");
        var deadline = clock.instant().plus(model.options().rootTimeout());
        return new BudgetLimits(4, Math.min(requested.maxTokens(), model.options().maxRootTokens()),
                requested.deadlineAt().isBefore(deadline) ? requested.deadlineAt() : deadline);
    }
}
