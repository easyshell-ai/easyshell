package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamExecutionDependencies.Admission;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.service.TeamFailure;
import com.easyshell.server.ai.team.service.ModelExecutionPolicy;
import com.easyshell.server.ai.team.worker.DefaultTeamWorkerCandidates.Qualification;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import com.easyshell.server.ai.team.model.FixedModelConfigurationDigest;
import com.easyshell.server.ai.team.model.TeamBudgetMode;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;

/** Single policy for locked admission and read-only scheduling hints. Deliberately not a Spring bean. */
public final class TeamRuntimePolicy implements Admission, Qualification, ModelExecutionPolicy {
    public static final String COORDINATOR_TEMPLATE = ProfessionalRegistration.TEMPLATE_REF;
    private final Options options;
    private final EntityManager em;
    private final LiteUserAccess users;
    private final RuntimeTrustedCatalog catalog;
    private final Clock clock;
    private final BoundReadFactsPolicy bound;

    public record Options(boolean teamEnabled, boolean executionEnabled, long maxRootTokens,
            long maxInputTokens, int maxOutputTokens, Duration rootTimeout, TeamBudgetMode budgetMode) {
        public Options(boolean teamEnabled, boolean executionEnabled, long maxRootTokens,
                long maxInputTokens, int maxOutputTokens, Duration rootTimeout) {
            this(teamEnabled, executionEnabled, maxRootTokens, maxInputTokens, maxOutputTokens, rootTimeout, TeamBudgetMode.STRICT);
        }
        public Options {
            Objects.requireNonNull(budgetMode);
            if (maxRootTokens < 2 || maxInputTokens < 1 || maxOutputTokens < 1 || maxOutputTokens > 100_000
                    || rootTimeout == null || rootTimeout.isNegative() || rootTimeout.isZero()
                    || rootTimeout.compareTo(Duration.ofMinutes(5)) > 0) throw new IllegalArgumentException();
        }
        public static Options disabled() {
            return new Options(false, false, 100_000, 64_000, 4096, Duration.ofSeconds(60));
        }
    }

    public TeamRuntimePolicy(Options options, EntityManager em, LiteUserAccess users,
                             RuntimeTrustedCatalog catalog, Clock clock) {
        this(options, em, users, catalog, clock, null);
    }
    public TeamRuntimePolicy(Options options, EntityManager em, LiteUserAccess users,
                             RuntimeTrustedCatalog catalog, Clock clock, BoundReadFactsPolicy bound) {
        this.options = Objects.requireNonNull(options); this.em = Objects.requireNonNull(em);
        this.users = Objects.requireNonNull(users); this.catalog = Objects.requireNonNull(catalog);
        this.clock = Objects.requireNonNull(clock);
        this.bound = bound;
    }
    public Options options() { return options; }
    @Override public TeamBudgetMode budgetMode() { return options.budgetMode(); }
    @Override public boolean enabled() { return options.teamEnabled() && options.executionEnabled(); }
    @Override public void requireEnabled() { require(enabled(), "TEAM_EXECUTION_DISABLED"); }

    @Override public Speaker requireCoordinator(AiChatSession session, AiTeamTopic topic, long userId) {
        var speaker = requireSnapshotCoordinator(session, topic, userId);
        require(ProfessionalRegistration.coordinator().equals(catalog.requireModelReadyRegistration()), "REGISTRATION_UNAVAILABLE");
        var template = catalog.template(COORDINATOR_TEMPLATE).orElseThrow(() -> failure("TEMPLATE_UNAVAILABLE"));
        require(COORDINATOR_TEMPLATE.equals(template.ref()) && ProfessionalRegistration.TEMPLATE_VERSION.equals(template.version())
                && template.nonSensitiveSystemPrompt() != null && !template.nonSensitiveSystemPrompt().isBlank(), "TEMPLATE_UNAVAILABLE");
        var config = catalog.configuration(template.ref()).orElseThrow(() -> failure("FIXED_CONFIGURATION_UNAVAILABLE"));
        FixedModelConfigurationDigest.requireValid(config);
        require(catalog.credentialAvailable(config.credential()), "CREDENTIAL_VERSION_UNAVAILABLE");
        require(!"default".equalsIgnoreCase(config.model()) && config.chatCompletionsPath().endsWith("/chat/completions"), "FIXED_CONFIGURATION_UNAVAILABLE");
        if (options.budgetMode() == TeamBudgetMode.STRICT) {
            var counter = catalog.counter(config).orElseThrow(() -> failure("TOKEN_COUNTER_UNAVAILABLE"));
            require(counter.id() != null && !counter.id().isBlank(), "TOKEN_COUNTER_UNAVAILABLE");
        }
        return speaker;
    }

    /** Recheck live identity/status without resolving mutable latest model/template configuration. */
    public Speaker requireSnapshotCoordinator(AiChatSession session, AiTeamTopic topic, long userId) {
        requireEnabled(); users.requireActive(userId);
        require(session != null && topic != null && session.getTeamEnabledAt() != null
                && Integer.valueOf(1).equals(session.getTeamSchemaVersion())
                && session.getArchivedAt() == null && session.getId().equals(topic.getSessionId())
                && topic.getState() == TopicState.OPEN, "GLOBAL_TEAM_REQUIRED");
        if (session.getResourceAgentId() != null) {
            require(bound != null, "BOUND_READ_DISABLED");
            // Identity/catalog hint only. Admission uses trusted context; model boundaries verify frozen scope.
            bound.requireReadOnlyHint(session);
        }
        var p = em.find(AiTeamParticipant.class, topic.getCoordinatorParticipantId());
        require(p != null && session.getId().equals(p.getSessionId()) && p.getKind() == ParticipantKind.AGENT
                && p.getState() == ParticipantState.ACTIVE && p.getAgentIdentityKind() == IdentityKind.PROFESSIONAL
                && p.getResourceAgentId() == null && COORDINATOR_TEMPLATE.equals(p.getTemplateRef()), "COORDINATOR_INELIGIBLE");
        var i = em.find(AiTeamIdentity.class, p.getAgentIdentityId());
        require(i != null && ProfessionalRegistration.IDENTITY_ID.equals(i.getId())
                && i.getState() == IdentityState.ACTIVE && i.getKind() == IdentityKind.PROFESSIONAL
                && i.getResourceAgentId() == null && ProfessionalRegistration.REGISTRATION_KEY.equals(i.getRegistrationKey())
                && p.getTemplateRef().equals(i.getTemplateRef()), "COORDINATOR_INELIGIBLE");
        return new Speaker(p.getId(), i.getId());
    }

    /** Called under session/topic locks, before backlog/reception/work locks. */
    public void requireAdmissionContext(AiChatSession session, long userId, String sourceIp,
            com.easyshell.server.ai.team.service.TeamAdmissionContext context) {
        if (context instanceof com.easyshell.server.ai.team.service.TeamAdmissionContext.Bound supplied) {
            require(bound != null, "BOUND_READ_DISABLED");
            var scope = supplied.preacquiredScope();
            require(Objects.equals(scope.userId(), userId) && Objects.equals(scope.sourceIp(), sourceIp), "BOUND_ACTOR_MISMATCH");
            bound.requirePreacquired(session, scope);
        } else require(session.getResourceAgentId() == null, "BOUND_CAPTURE_REQUIRED");
    }

    @Override public boolean eligible(AiChatSession session, AiTeamTopic topic, long userId) {
        if (!enabled()) return false;
        try { requireCoordinator(session, topic, userId); return true; }
        catch (RuntimeException unavailable) { return false; }
    }
    @Override public BudgetLimits clamp(BudgetLimits requested) {
        requireEnabled();
        var deadline = clock.instant().plus(options.rootTimeout());
        return new BudgetLimits(1, Math.min(requested.maxTokens(), options.maxRootTokens()),
                requested.deadlineAt().isBefore(deadline) ? requested.deadlineAt() : deadline);
    }
    static void require(boolean ok, String reason) { if (!ok) throw failure(reason); }
    static TeamFailure failure(String reason) { return new TeamFailure(409, reason); }
}
