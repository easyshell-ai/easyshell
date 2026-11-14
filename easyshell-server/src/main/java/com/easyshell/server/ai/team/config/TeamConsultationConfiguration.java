package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.model.TeamModelAdapter;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.runtime.*;
import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.ai.team.worker.*;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.core.env.Environment;
import java.time.Clock;

/** Explicit B3 branch. Delegates are values inside a holder, never duplicate interface beans. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"easyshell.ai.team.enabled", "easyshell.ai.team.execution.enabled",
        "easyshell.ai.team.consultation.enabled"}, havingValue = "true")
public class TeamConsultationConfiguration {
    record Delegates(TeamRuntimePolicy policy, TeamRuntimeInputs single) {}

    @Bean Delegates teamConsultationDelegates(TeamRuntimeSettings settings, EntityManager em, LiteUserAccess users,
            RuntimeTrustedCatalog catalog, RuntimeInputStore store, SensitiveDataFilter filter, ObjectMapper json,
            @Qualifier("teamRuntimeClock") Clock clock, PlatformTransactionManager transactions,
            ObjectProvider<BoundReadFactsPolicy> bound) {
        var policy = new TeamRuntimePolicy(settings.policy(), em, users, catalog, clock, bound.getIfAvailable());
        return new Delegates(policy, new TeamRuntimeInputs(em, store, policy, catalog, filter, json, clock, transactions));
    }
    @Bean ModelExecutionPolicy teamConsultationModelPolicy(Delegates delegates) {
        return new ModelExecutionPolicy() {
            @Override public boolean enabled() { return delegates.policy().enabled(); }
            @Override public com.easyshell.server.ai.team.model.TeamBudgetMode budgetMode() { return delegates.policy().budgetMode(); }
        };
    }
    @Bean ConsultationRuntimePolicy teamConsultationPolicy(TeamRuntimeSettings settings) {
        return new ConsultationRuntimePolicy(() -> settings.policy().teamEnabled() && settings.policy().executionEnabled(), true);
    }
    @Bean RuntimeTeamRosterProvider teamConsultationRoster(@Qualifier("teamConsultationModelPolicy") ModelExecutionPolicy models, ConsultationRuntimePolicy policy,
            RuntimeTrustedCatalog catalog) {
        var roster = new RuntimeTeamRosterProvider(models, policy, catalog);
        try { roster.requireRoster(com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode.CONSULTATION_V1); }
        catch (RuntimeException unavailable) { throw new IllegalStateException("TEAM_RUNTIME_CATALOG_UNAVAILABLE"); }
        return roster;
    }
    @Bean ConsultationAwareAdmission teamConsultationAdmission(Delegates delegates, ConsultationRuntimePolicy policy,
            @Qualifier("teamRuntimeClock") Clock clock) {
        return new ConsultationAwareAdmission(delegates.policy(), policy, clock);
    }
    @Bean JpaConsultationInputStore teamConsultationInputStore(EntityManager em) { return new JpaConsultationInputStore(em); }
    @Bean TeamCoordinatorDecisionParser teamCoordinatorDecisionParser() { return new TeamCoordinatorDecisionParser(); }
    @Bean JpaConsultationCaptureAuthority teamConsultationCaptureAuthority(EntityManager em, ConsultationInputStore inputs,
            ConsultationRuntimePolicy policy, LiteUserAccess users, TeamCoordinatorDecisionParser decisions,
            @Qualifier("teamRuntimeClock") Clock clock, ObjectProvider<BoundReadFactsPolicy> bound) {
        return new JpaConsultationCaptureAuthority(em, inputs, policy, users, decisions, clock, bound.getIfAvailable());
    }
    @Bean ConsultationRuntimeInputs teamConsultationInputs(ConsultationRuntimePolicy policy, RuntimeTrustedCatalog catalog,
            ConsultationCaptureAuthority authority, ConsultationInputStore store, SensitiveDataFilter filter,
            ObjectMapper json, @Qualifier("teamRuntimeClock") Clock clock, TeamRuntimeSettings settings,
            PlatformTransactionManager transactions) {
        return new ConsultationRuntimeInputs(policy, catalog, authority, store, filter, json, clock, settings.policy(), transactions);
    }
    @Bean PhaseAwareRuntimeInputs teamPhaseInputs(EntityManager em, Delegates delegates, ConsultationRuntimeInputs inputs,
            ConsultationInputStore store, ConsultationRuntimePolicy policy, LiteUserAccess users, ObjectMapper json,
            @Qualifier("teamRuntimeClock") Clock clock, PlatformTransactionManager transactions,
            ObjectProvider<BoundReadFactsPolicy> bound) {
        return new PhaseAwareRuntimeInputs(em, delegates.single(), inputs, store, policy, users, json, clock, transactions, bound.getIfAvailable());
    }
    @Bean RuntimeConsultationExecutionPolicy teamConsultationExecutionPolicy(EntityManager em, Delegates delegates,
            ConsultationRuntimePolicy policy, RuntimeTeamRosterProvider roster, TeamRuntimeSettings settings,
            ObjectProvider<BoundReadFactsPolicy> bound) {
        return new RuntimeConsultationExecutionPolicy(em, delegates.policy(), policy, roster, settings.envelopes(), bound.getIfAvailable());
    }
    @Bean RuntimeWorkerQualification teamConsultationWorkerQualification(Delegates delegates, RuntimeConsultationExecutionPolicy policy) {
        return new RuntimeWorkerQualification(delegates.policy(), policy);
    }
    @Bean RuntimeTeamMessageAcceptedHook teamConsultationAcceptedHook(EntityManager em, Delegates delegates,
            TeamExecutionService execution, JpaTeamBacklogCapacity capacity, @Qualifier("teamRuntimeClock") Clock clock,
            PlatformTransactionManager transactions, ConsultationRuntimePolicy policy, ConsultationRuntimeInputs inputs) {
        return new RuntimeTeamMessageAcceptedHook(em, delegates.policy(), execution, delegates.single(), capacity, clock,
                transactions, policy, inputs);
    }
    @Bean RuntimeModelTeamQualificationProvider teamConsultationQualification(EntityManager em, Delegates delegates,
            PlatformTransactionManager transactions, ConsultationRuntimePolicy policy, RuntimeConsultationExecutionPolicy eligibility,
            ObjectProvider<BoundReadFactsPolicy> bound) {
        return new RuntimeModelTeamQualificationProvider(em, delegates.policy(), transactions, policy, eligibility, bound.getIfAvailable());
    }
    @Bean DefaultTeamConsultationService teamConsultationService(EntityManager em, AiChatSessionRepository sessions,
            AiTeamWorkItemRepository works, AiTeamRunRepository runs, AiTeamCallRepository calls, AiTeamModelInputRepository inputs,
            TeamConsultationPorts.Policy policy, TeamConsultationPorts.Inputs writer, TeamConsultationPorts.Transcript messages,
            TeamTranscriptAppender transcript, TeamExecutionDependencies.LifecycleEvents events, LiteUserAccess users,
             ObjectMapper json, @Qualifier("teamRuntimeClock") Clock clock, PlatformTransactionManager transactions,
             Environment environment, ObjectProvider<ModelScopeCodec> codecs, ObjectProvider<ResourceScopeVerifier> verifiers) {
        if (environment.getProperty("easyshell.ai.team.bound-read.enabled", Boolean.class, false)) {
            return new DefaultTeamConsultationService(em, sessions, works, runs, calls, inputs, policy, writer, messages,
                    transcript, events, users, json, clock, transactions, codecs.getObject(), verifiers.getObject());
        }
        return new DefaultTeamConsultationService(em, sessions, works, runs, calls, inputs, policy, writer, messages,
                transcript, events, users, json, clock, transactions);
    }
    @Bean DefaultTeamExpertCommitContext teamExpertContext(EntityManager em) { return new DefaultTeamExpertCommitContext(em); }
    @Bean DefaultTeamRootAdvanceCandidates teamRootAdvanceCandidates(EntityManager em, ConsultationRuntimePolicy policy,
            @Qualifier("teamRuntimeClock") Clock clock) { return new DefaultTeamRootAdvanceCandidates(em, policy::enabled, clock); }
    @Bean DefaultTeamConsultationExpiryCandidates teamConsultationExpiryCandidates(EntityManager em,
            @Qualifier("teamRuntimeClock") Clock clock, ConsultationRuntimePolicy policy) {
        return new DefaultTeamConsultationExpiryCandidates(em, clock, policy::enabled);
    }
    @Bean BoundedTeamWorker teamConsultationWorker(TeamWorkerOptions options, TeamExecutionService execution,
            TeamModelAdapter model, TrustedRequestResolver resolver, TeamWorkerCandidates candidates,
            TeamWorkerResultMapper mapper, TeamCancellationExecutor cancellations, TeamConsultationService consultation,
            TeamExpertCommitContext experts, TeamRootAdvanceCandidates advancing, TeamConsultationExpiryCandidates expiry) {
        return new BoundedTeamWorker(options, execution, model, resolver, candidates, mapper, cancellations,
                consultation, experts, advancing, expiry);
    }
    @Bean SmartInitializingSingleton teamConsultationUniquePorts(ListableBeanFactory beans,
            @Qualifier("teamConsultationModelPolicy") ModelExecutionPolicy models,
            ConsultationAwareAdmission admission, PhaseAwareRuntimeInputs inputs, RuntimeWorkerQualification scheduling,
            RuntimeTeamRosterProvider roster, RuntimeTeamMessageAcceptedHook hook, RuntimeModelTeamQualificationProvider qualification,
            ConsultationRuntimePolicy consultation) {
        return () -> {
            unique(beans, ModelExecutionPolicy.class, models, "TEAM_RUNTIME_POLICY_AMBIGUOUS");
            unique(beans, ConsultationPolicy.class, consultation, "TEAM_RUNTIME_CONSULTATION_POLICY_AMBIGUOUS");
            unique(beans, TeamExecutionDependencies.Admission.class, admission, "TEAM_RUNTIME_ADMISSION_AMBIGUOUS");
            unique(beans, TeamExecutionDependencies.ModelInputs.class, inputs, "TEAM_RUNTIME_INPUTS_AMBIGUOUS");
            unique(beans, TrustedRequestResolver.class, inputs, "TEAM_RUNTIME_RESOLVER_AMBIGUOUS");
            unique(beans, DefaultTeamWorkerCandidates.Qualification.class, scheduling, "TEAM_RUNTIME_SCHEDULING_AMBIGUOUS");
            unique(beans, ModelTeamRegistrationProvider.class, roster, "TEAM_RUNTIME_REGISTRATION_AMBIGUOUS");
            unique(beans, TeamMessageAcceptedHook.class, hook, "TEAM_RUNTIME_ACCEPTED_HOOK_AMBIGUOUS");
            unique(beans, ModelTeamQualificationProvider.class, qualification, "TEAM_RUNTIME_QUALIFICATION_AMBIGUOUS");
        };
    }
    private static <T> void unique(ListableBeanFactory beans, Class<T> type, T expected, String reason) {
        var all = beans.getBeansOfType(type).values();
        if (all.size() != 1 || all.iterator().next() != expected) throw new IllegalStateException(reason);
    }
}
