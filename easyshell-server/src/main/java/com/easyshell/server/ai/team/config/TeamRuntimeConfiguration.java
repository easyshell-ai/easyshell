package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.credential.AiTeamCredentialRepository;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.execution.contract.InitialStateCapture;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.runtime.*;
import com.easyshell.server.ai.team.runtime.facts.BoundFactsPorts;
import com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec;
import com.easyshell.server.ai.team.runtime.facts.*;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.tool.scope.*;
import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.ai.team.worker.*;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

/** No production counter is supplied: explicit activation requires a qualified trusted SPI bean. */
@Configuration(proxyBeanMethods = false)
@Import({TeamConsultationConfiguration.class, TeamConsultationFlagConfiguration.class})
@ConditionalOnProperty(name = {"easyshell.ai.team.enabled", "easyshell.ai.team.execution.enabled"}, havingValue = "true")
public class TeamRuntimeConfiguration {
    @Bean TeamRuntimeSettings teamRuntimeSettings(Environment environment) { return TeamRuntimeSettings.read(environment); }
    @Bean Clock teamRuntimeClock() { return Clock.systemUTC(); }

    @Bean
    @ConditionalOnProperty(name = "easyshell.ai.team.bound-read.enabled", havingValue = "true")
    BoundReadFactsPolicy boundReadFactsPolicy(ConsultationRuntimePolicy consultation,
            BoundFactsPorts.Resources resources, ResourceScopeVerifier verifier, RuntimeBoundModelScopeCodec codec) {
        return new BoundReadFactsPolicy(true, consultation, resources, verifier, codec);
    }

    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.bound-read.enabled", havingValue = "true")
    RuntimeBoundModelScopeCodec teamBoundScopeCodec(ObjectMapper mapper) { return new RuntimeBoundModelScopeCodec(mapper); }

    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.bound-read.enabled", havingValue = "true")
    ResourceScopeVerifier teamBoundResourceVerifier(ResourceAgentService resources) {
        return new CurrentTransactionTeamScopeVerifier(resources);
    }

    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.bound-read.enabled", havingValue = "true")
    UserSubmissionScopeVerifier teamBoundUserVerifier(ResourceAgentService resources) {
        return resources::requireExactReadScopeInCurrentTransaction;
    }

    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.bound-read.enabled", havingValue = "true")
    BoundFactsPorts.Resources teamBoundResources(ResourceAgentService resources) {
        return new CurrentTransactionBoundResources(resources);
    }

    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.bound-read.enabled", havingValue = "true")
    BoundFactsCollector teamBoundFactsCollector(EntityManager em, BoundFactsPorts.Resources resources,
            ScopedReadToolFactory tools, LiteUserAccess users, ResourceAgentService agents, ObjectMapper mapper,
            SensitiveDataFilter filter, @Qualifier("teamRuntimeClock") Clock clock, PlatformTransactionManager transactions) {
        return new DefaultBoundFactsCollector(em, resources, tools.transactionalReader(users, agents),
                new ScopedToolOutput(mapper, filter), mapper, clock, transactions);
    }

    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.bound-read.enabled", havingValue = "true")
    InitialStateCapture teamBoundInitialCapture(BoundFactsCollector collector, RuntimeBoundModelScopeCodec codec,
            PlatformTransactionManager transactions) {
        return new RuntimeInitialStateCapture(collector, codec, transactions);
    }

    @Bean DeploymentTeamCatalog teamRuntimeCatalog(TeamRuntimeSettings settings,
            ObjectProvider<RuntimeTrustedCatalog.TokenCounter> counters, AiTeamCredentialRepository credentials) {
        if (settings.policy().budgetMode() == com.easyshell.server.ai.team.model.TeamBudgetMode.ACTUAL_USAGE)
            return new DeploymentTeamCatalog(settings, null, credentials);
        java.util.List<RuntimeTrustedCatalog.TokenCounter> trusted;
        try { trusted = counters.stream().toList(); }
        catch (RuntimeException unavailable) { throw new IllegalStateException("TEAM_RUNTIME_COUNTER_UNAVAILABLE"); }
        if (trusted.size() != 1) throw new IllegalStateException("TEAM_RUNTIME_COUNTER_UNAVAILABLE");
        return new DeploymentTeamCatalog(settings, trusted.get(0), credentials);
    }

    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.consultation.enabled", havingValue = "false", matchIfMissing = true)
    TeamRuntimePolicy teamRuntimePolicy(TeamRuntimeSettings settings, EntityManager em,
            LiteUserAccess users, RuntimeTrustedCatalog catalog, @Qualifier("teamRuntimeClock") Clock clock) {
        return new TeamRuntimePolicy(settings.policy(), em, users, catalog, clock);
    }
    @Bean JpaRuntimeInputStore teamRuntimeInputStore(EntityManager em) { return new JpaRuntimeInputStore(em); }
    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.consultation.enabled", havingValue = "false", matchIfMissing = true)
    TeamRuntimeInputs teamRuntimeInputs(EntityManager em, RuntimeInputStore store, TeamRuntimePolicy policy,
            RuntimeTrustedCatalog catalog, SensitiveDataFilter filter, ObjectMapper json,
            @Qualifier("teamRuntimeClock") Clock clock, PlatformTransactionManager transactions) {
        return new TeamRuntimeInputs(em, store, policy, catalog, filter, json, clock, transactions);
    }
    @Bean JpaTeamBacklogCapacity teamBacklogCapacity(EntityManager em, PlatformTransactionManager transactions,
            TeamRuntimeSettings settings) {
        return new JpaTeamBacklogCapacity(em, transactions, new JpaTeamBacklogCapacity.Options(true,
                settings.sessionBacklog(), settings.userBacklog(), settings.globalBacklog()));
    }
    @Bean DefaultTeamExecutionService teamExecutionService(EntityManager em, AiChatSessionRepository sessions,
            AiTeamWorkItemRepository works, AiTeamRunRepository runs, AiTeamCallRepository calls,
            LiteUserAccess users, TeamExecutionDependencies.Admission admission,
            TeamExecutionDependencies.ModelInputs inputs, TeamExecutionDependencies.LifecycleEvents events,
             TeamTranscriptAppender transcript, ObjectMapper json, @Qualifier("teamRuntimeClock") Clock clock,
             PlatformTransactionManager transactions, Environment environment,
             ObjectProvider<InitialStateCapture> captures, ObjectProvider<ModelScopeCodec> codecs,
             ObjectProvider<ResourceScopeVerifier> verifiers) {
        if (environment.getProperty("easyshell.ai.team.bound-read.enabled", Boolean.class, false)) {
            return new DefaultTeamExecutionService(em, sessions, works, runs, calls, users, admission, inputs,
                    events, transcript, json, clock, transactions, captures.getObject(), codecs.getObject(), verifiers.getObject());
        }
        return new DefaultTeamExecutionService(em, sessions, works, runs, calls, users, admission, inputs,
                events, transcript, json, clock, transactions);
    }
    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.consultation.enabled", havingValue = "false", matchIfMissing = true)
    RuntimeTeamMessageAcceptedHook teamMessageAcceptedHook(EntityManager em, TeamRuntimePolicy policy,
            TeamExecutionService execution, TeamRuntimeInputs inputs, JpaTeamBacklogCapacity capacity,
            @Qualifier("teamRuntimeClock") Clock clock, PlatformTransactionManager transactions) {
        return new RuntimeTeamMessageAcceptedHook(em, policy, execution, inputs, capacity, clock, transactions);
    }
    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.consultation.enabled", havingValue = "false", matchIfMissing = true)
    RuntimeModelTeamRegistrationProvider teamModelRegistrationProvider(TeamRuntimePolicy policy,
            RuntimeTrustedCatalog catalog) { return new RuntimeModelTeamRegistrationProvider(policy, catalog); }
    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.consultation.enabled", havingValue = "false", matchIfMissing = true)
    RuntimeModelTeamQualificationProvider teamModelQualificationProvider(EntityManager em,
            TeamRuntimePolicy policy, PlatformTransactionManager transactions) {
        return new RuntimeModelTeamQualificationProvider(em, policy, transactions);
    }
    @Bean DefaultFixedModelFactory teamFixedModelFactory(CredentialResolver credentials) {
        return new DefaultFixedModelFactory(credentials);
    }
    @Bean DefaultTeamModelAdapter teamModelAdapter(FixedModelFactory factory, SensitiveDataFilter filter) {
        return new DefaultTeamModelAdapter(factory, filter);
    }
    @Bean DefaultTeamWorkerCandidates teamWorkerCandidates(EntityManager em, @Qualifier("teamRuntimeClock") Clock clock,
            DefaultTeamWorkerCandidates.Qualification qualification) {
        return new DefaultTeamWorkerCandidates(em, clock, qualification);
    }
    @Bean DefaultTeamWorkerResultMapper teamWorkerResultMapper() { return new DefaultTeamWorkerResultMapper(); }
    @Bean TeamWorkerOptions teamWorkerOptions(TeamRuntimeSettings settings) {
        return new TeamWorkerOptions(true, settings.workerId(), settings.lease(), settings.scanLimit());
    }
    @Bean TeamCancellationExecutor teamCancellationExecutor() { return new TeamCancellationExecutor(); }
    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.consultation.enabled", havingValue = "false", matchIfMissing = true)
    BoundedTeamWorker teamWorker(TeamWorkerOptions options, TeamExecutionService execution,
            TeamModelAdapter model, TrustedRequestResolver resolver, TeamWorkerCandidates candidates,
            TeamWorkerResultMapper mapper, TeamCancellationExecutor cancellations) {
        return new BoundedTeamWorker(options, execution, model, resolver, candidates, mapper, cancellations);
    }
    @Bean TeamWorkerLifecycle teamWorkerLifecycle(BoundedTeamWorker worker, TeamRuntimeSettings settings,
            TeamCancellationExecutor cancellations) {
        return new TeamWorkerLifecycle(worker, settings, cancellations);
    }
    @Bean @ConditionalOnProperty(name = "easyshell.ai.team.consultation.enabled", havingValue = "false", matchIfMissing = true)
    SmartInitializingSingleton teamRuntimeUniquePolicy(ObjectProvider<ModelExecutionPolicy> policies,
            TeamRuntimePolicy central, ObjectProvider<ModelTeamQualificationProvider> qualifications,
            RuntimeModelTeamQualificationProvider qualification,
            ObjectProvider<TeamMessageAcceptedHook> hooks, RuntimeTeamMessageAcceptedHook acceptedHook,
            ObjectProvider<ModelTeamRegistrationProvider> registrations,
            RuntimeModelTeamRegistrationProvider registration) {
        return () -> {
            var all = policies.stream().toList();
            if (all.size() != 1 || all.get(0) != central) throw new IllegalStateException("TEAM_RUNTIME_POLICY_AMBIGUOUS");
            var projections = qualifications.stream().toList();
            if (projections.size() != 1 || projections.get(0) != qualification) {
                throw new IllegalStateException("TEAM_RUNTIME_QUALIFICATION_AMBIGUOUS");
            }
            var accepted = hooks.stream().toList();
            if (accepted.size() != 1 || accepted.get(0) != acceptedHook) {
                throw new IllegalStateException("TEAM_RUNTIME_ACCEPTED_HOOK_AMBIGUOUS");
            }
            var providers = registrations.stream().toList();
            if (providers.size() != 1 || providers.get(0) != registration) {
                throw new IllegalStateException("TEAM_RUNTIME_REGISTRATION_AMBIGUOUS");
            }
        };
    }
}
