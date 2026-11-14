package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.team.entity.AiTeamWorkItem;
import com.easyshell.server.ai.team.entity.AiTeamCall;
import com.easyshell.server.ai.team.entity.AiTeamRun;
import com.easyshell.server.ai.team.entity.AiTeamTopic;
import com.easyshell.server.ai.model.entity.AiChatSession;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/** Integration obligations, not optional callbacks. No default/no-op implementations or beans. */
public final class TeamExecutionDependencies {
    private TeamExecutionDependencies() {}

    /** Main owns effective policy/template qualification; called inside the locked transaction. */
    public interface Admission {
        void requireEnabled();
        Speaker requireCoordinator(AiChatSession session, AiTeamTopic topic, long initiatorUserId);
        BudgetLimits clamp(BudgetLimits requested);
    }

    /**
     * Provider input is NOT in the current Call schema. Main must supply a durable, immutable,
     * sanitized input/config snapshot. Returns its persisted AiTeamModelInput ID, never inputRef
     * echoed without validation. Called BEFORE first Call INSERT, so it must not require Call to
     * exist. Joins current transaction, verifies source USER_SUBMISSION/session/topic/work,
     * source sender=work initiator, cutoff, speaker identity/template, configuration/digests and
     * bounded counted input+output reservation. No in-memory map or provider/network access.
     */
    public interface ModelInputs {
        String bind(CallRef call, String configurationRef, String inputRef, String inputDigest,
                  long reservedTokens, long maxOutputTokens);
    }

    /**
     * Bridge to shared TeamTranscriptAppender typed execution events (TeamExecutionLifecycleEvents).
     * Must append through that authority, MANDATORY in current transaction; no raw event writer.
     * No no-op implementation: failed/missing bridge must prevent execution bean registration.
     */
    public interface LifecycleEvents {
        default void append(AiTeamWorkItem work, AiTeamRun run, AiTeamCall call) {
            append(work, run, call, new AgentLifecycleActor());
        }

        /** Bridge validates actual USER; never substitutes the work's initiator for this source. */
        void append(AiTeamWorkItem work, AiTeamRun run, AiTeamCall call, LifecycleActor actor);
    }

    /** Server-only event source; bridge validates USER through LiteUserAccess, Agent through ledger. */
    public sealed interface LifecycleActor permits AgentLifecycleActor, UserLifecycleActor, SystemLifecycleActor {}
    public record AgentLifecycleActor() implements LifecycleActor {}
    public record UserLifecycleActor(long userId) implements LifecycleActor {
        public UserLifecycleActor { if (userId <= 0) throw new IllegalArgumentException("INVALID_USER"); }
    }
    public record SystemLifecycleActor() implements LifecycleActor {}
}
