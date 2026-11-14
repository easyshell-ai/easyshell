package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.credential.*;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.runtime.*;
import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.ai.team.worker.*;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TeamRuntimeConfigurationTest {
    private final EntityManager em = mock(EntityManager.class);
    private final AiTeamCredentialRepository metadata = mock(AiTeamCredentialRepository.class);
    private final CredentialResolver secrets = mock(CredentialResolver.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(TeamRuntimeConfiguration.class, TeamConsultationFlagConfiguration.class)
            // A shared EntityManager is not owned by this test application context. Suppress
            // inferred close() destruction; retain every business interaction for verification.
            .withBean(EntityManager.class, () -> em,
                    definition -> ((AbstractBeanDefinition) definition).setDestroyMethodName(""))
            .withBean(AiTeamCredentialRepository.class, () -> metadata)
            .withBean(CredentialResolver.class, () -> secrets)
            .withBean(PlatformTransactionManager.class, () -> transactions)
            .withBean(AiChatSessionRepository.class, () -> mock(AiChatSessionRepository.class))
            .withBean(AiTeamWorkItemRepository.class, () -> mock(AiTeamWorkItemRepository.class))
            .withBean(AiTeamRunRepository.class, () -> mock(AiTeamRunRepository.class))
            .withBean(AiTeamCallRepository.class, () -> mock(AiTeamCallRepository.class))
            .withBean(AiTeamModelInputRepository.class, () -> mock(AiTeamModelInputRepository.class))
            .withBean(LiteUserAccess.class, () -> mock(LiteUserAccess.class))
            .withBean(SensitiveDataFilter.class, SensitiveDataFilter::new)
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(TeamTranscriptAppender.class, () -> mock(TeamTranscriptAppender.class))
            .withBean(TeamExecutionDependencies.LifecycleEvents.class, () -> mock(TeamExecutionDependencies.LifecycleEvents.class))
            .withBean(TeamConsultationPorts.Transcript.class, () -> mock(TeamConsultationPorts.Transcript.class));

    @Test void disabledVariantsIgnoreInvalidConfigurationAndHaveNoRuntimeEffects() {
        for (String[] flags : List.of(new String[]{}, new String[]{"easyshell.ai.team.enabled=true"},
                new String[]{"easyshell.ai.team.execution.enabled=true"},
                new String[]{"easyshell.ai.team.enabled=false", "easyshell.ai.team.execution.enabled=false"})) {
            context.withPropertyValues(flags).withPropertyValues("easyshell.ai.team.execution.max-output-tokens=invalid")
                    .run(application -> {
                        assertThat(application).hasNotFailed().doesNotHaveBean(TeamRuntimeSettings.class)
                                .doesNotHaveBean(RuntimeTrustedCatalog.class).doesNotHaveBean(TeamRuntimePolicy.class)
                                .doesNotHaveBean(TeamExecutionService.class).doesNotHaveBean(TeamWorkerCandidates.class)
                                .doesNotHaveBean(FixedModelFactory.class).doesNotHaveBean(TeamModelAdapter.class)
                                .doesNotHaveBean(BoundedTeamWorker.class).doesNotHaveBean(TeamWorkerLifecycle.class)
                                .doesNotHaveBean(ModelTeamQualificationProvider.class)
                                .doesNotHaveBean(TeamCancellationExecutor.class)
                                .doesNotHaveBean(TeamWorkerOptions.class);
                    });
        }
        verifyNoInteractions(em, metadata, secrets, transactions);
    }

    @Test void explicitEnableWithoutConfigurationFailsWithSanitizedCode() {
        context.withPropertyValues(enabled()).run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasRootCauseMessage("TEAM_RUNTIME_CONFIGURATION_INVALID");
        });
        verifyNoInteractions(metadata, secrets, em);
    }

    @Test void productionHasNoCounterFallback() {
        configured().run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasRootCauseMessage("TEAM_RUNTIME_COUNTER_UNAVAILABLE");
        });
        verifyNoInteractions(metadata, secrets, em);
    }

    @Test void multipleCountersAreRejectedBeforeMetadataRead() {
        configured().withBean("counterA", RuntimeTrustedCatalog.TokenCounter.class, () -> counter("http://127.0.0.1:1"))
                .withBean("counterB", RuntimeTrustedCatalog.TokenCounter.class, () -> counter("http://127.0.0.1:1"))
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure()).hasRootCauseMessage("TEAM_RUNTIME_COUNTER_UNAVAILABLE");
                });
        verifyNoInteractions(metadata, secrets);
    }

    @Test void rotatedOrMissingMetadataPreventsStartupWithoutReadingCiphertext() {
        when(metadata.findById(AiTeamCredentialWriter.OPENAI_KEY)).thenReturn(Optional.empty());
        withCounter().run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasRootCauseMessage("TEAM_RUNTIME_CATALOG_UNAVAILABLE");
        });
        verify(metadata).findById(AiTeamCredentialWriter.OPENAI_KEY);
        verifyNoMoreInteractions(metadata);
        verifyNoInteractions(secrets);
    }

    @Test void completeGraphUsesSameCentralPolicyAndDurableBridgeWithUniqueQualification() {
        availableMetadata();
        withCounter().run(application -> {
            assertThat(application).hasNotFailed().hasSingleBean(TeamExecutionService.class)
                    .doesNotHaveBean(BoundReadFactsPolicy.class)
                    .hasSingleBean(ModelExecutionPolicy.class).hasSingleBean(ModelTeamQualificationProvider.class)
                    .hasSingleBean(TeamExecutionDependencies.Admission.class)
                    .hasSingleBean(DefaultTeamWorkerCandidates.Qualification.class)
                    .hasSingleBean(TrustedRequestResolver.class).hasSingleBean(TeamExecutionDependencies.ModelInputs.class)
                    .hasSingleBean(TeamMessageAcceptedHook.class).hasSingleBean(ModelTeamRegistrationProvider.class);
            var central = application.getBean(TeamRuntimePolicy.class);
            assertThat(application.getBean(ModelExecutionPolicy.class)).isSameAs(central);
            assertThat(application.getBean(TeamExecutionDependencies.Admission.class)).isSameAs(central);
            assertThat(application.getBean(DefaultTeamWorkerCandidates.Qualification.class)).isSameAs(central);
            assertThat(application.getBean(TeamMessageAcceptedHook.class))
                    .isSameAs(application.getBean(RuntimeTeamMessageAcceptedHook.class));
            assertThat(application.getBean(ModelTeamRegistrationProvider.class))
                    .isSameAs(application.getBean(RuntimeModelTeamRegistrationProvider.class));
            assertThat(application.getBean(TrustedRequestResolver.class)).isSameAs(application.getBean(TeamRuntimeInputs.class));
            assertThat(ReflectionTestUtils.getField(application.getBean(ModelTeamQualificationProvider.class), "policy"))
                    .isSameAs(central);
            assertThat(ReflectionTestUtils.getField(application.getBean(DefaultTeamModelAdapter.class), "models")).isNull();
            assertThat(application.getBean(TeamWorkerLifecycle.class).isRunning()).isTrue();
            // Initial tick delay is one minute in this graph-only test; no database scan/model request.
            verifyNoInteractions(em, secrets);
            verify(metadata).findById(AiTeamCredentialWriter.OPENAI_KEY);
            verifyNoMoreInteractions(metadata);
        });
    }

    @Test void extraPolicyOrQualificationCannotSilentlyShadowCentralAuthority() {
        availableMetadata();
        withCounter().withBean("otherPolicy", ModelExecutionPolicy.class, () -> () -> true)
                .run(application -> assertThat(application).hasFailed());
        withCounter().withBean("otherQualification", ModelTeamQualificationProvider.class,
                () -> (session, user) -> new ModelTeamQualificationProvider.Qualification(true, "FAKE"))
                .run(application -> assertThat(application).hasFailed());
    }

    @Test void consultationWithoutModelEnableFailsBeforeStorageOrModelConfiguration() {
        context.withPropertyValues("easyshell.ai.team.consultation.enabled=true").run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasMessage("TEAM_CONSULTATION_FLAGS_INVALID");
        });
        verifyNoInteractions(em, secrets, transactions);
    }

    @Test void boundReadWithoutConsultationOrExecutionIsRejectedBeforeStorage() {
        for (String[] flags : List.of(
                new String[]{"easyshell.ai.team.bound-read.enabled=true"},
                new String[]{"easyshell.ai.team.enabled=true", "easyshell.ai.team.execution.enabled=true",
                        "easyshell.ai.team.bound-read.enabled=true"})) {
            context.withPropertyValues(flags).run(application -> {
                assertThat(application).hasFailed();
                assertThat(application.getStartupFailure()).hasMessage("TEAM_CONSULTATION_FLAGS_INVALID");
            });
        }
        verifyNoInteractions(em, metadata, secrets, transactions);
    }

    @Test void boundReadRequiresEveryRealPortAndNeverFallsBack() {
        availableMetadata();
        configured().withPropertyValues("easyshell.ai.team.consultation.enabled=true",
                "easyshell.ai.team.bound-read.enabled=true",
                "easyshell.ai.team.consultation.operations-tokens=12000",
                "easyshell.ai.team.consultation.security-tokens=12000",
                "easyshell.ai.team.consultation.summary-tokens=24000")
                .withBean(RuntimeTrustedCatalog.TokenCounter.class, () -> counter("http://127.0.0.1:1"))
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure()).hasStackTraceContaining("ResourceAgentService");
                });
        verify(metadata, atLeastOnce()).findById(AiTeamCredentialWriter.OPENAI_KEY);
        verifyNoInteractions(secrets);
    }

    @Test void explicitBoundReadWiresOneRealAuthorityGraph() {
        availableMetadata();
        var resources = mock(com.easyshell.server.ai.resource.ResourceAgentService.class);
        var tools = new com.easyshell.server.ai.tool.scope.ScopedReadToolFactory(
                new com.easyshell.server.ai.tool.scope.ScopedToolAccess(mock(LiteUserAccess.class), resources::revalidateReadScope),
                mock(com.easyshell.server.repository.AgentRepository.class),
                mock(com.easyshell.server.repository.AgentTagRepository.class),
                mock(com.easyshell.server.repository.TagRepository.class),
                mock(com.easyshell.server.repository.ClusterRepository.class), new ObjectMapper(), new SensitiveDataFilter());
        configured().withPropertyValues("easyshell.ai.team.consultation.enabled=true",
                "easyshell.ai.team.bound-read.enabled=true",
                "easyshell.ai.team.consultation.operations-tokens=12000",
                "easyshell.ai.team.consultation.security-tokens=12000",
                "easyshell.ai.team.consultation.summary-tokens=24000")
                .withBean(RuntimeTrustedCatalog.TokenCounter.class, () -> counter("http://127.0.0.1:1"))
                .withBean(com.easyshell.server.ai.resource.ResourceAgentService.class, () -> resources)
                .withBean(com.easyshell.server.ai.tool.scope.ScopedReadToolFactory.class, () -> tools)
                .run(application -> assertThat(application).hasNotFailed()
                        .hasSingleBean(BoundReadFactsPolicy.class)
                        .hasSingleBean(com.easyshell.server.ai.team.runtime.facts.BoundFactsCollector.class)
                        .hasSingleBean(com.easyshell.server.ai.team.execution.contract.InitialStateCapture.class)
                        .hasSingleBean(ModelScopeCodec.class).hasSingleBean(ResourceScopeVerifier.class)
                        .hasSingleBean(UserSubmissionScopeVerifier.class)
                        .hasSingleBean(ModelExecutionPolicy.class).hasSingleBean(TeamExecutionDependencies.Admission.class)
                        .hasSingleBean(TeamExecutionDependencies.ModelInputs.class).hasSingleBean(TrustedRequestResolver.class));
        verifyNoInteractions(resources, secrets);
    }

    @Test void invalidConsultationAndBoundFlagCombinationsFailBeforeRuntimeConstruction() {
        for (String[] flags : List.of(
                new String[]{"easyshell.ai.team.consultation.enabled=true", "easyshell.ai.team.enabled=true"},
                new String[]{"easyshell.ai.team.consultation.enabled=true", "easyshell.ai.team.execution.enabled=true"},
                new String[]{"easyshell.ai.team.bound-read.enabled=true", "easyshell.ai.team.consultation.enabled=true",
                        "easyshell.ai.team.execution.enabled=true"})) {
            context.withPropertyValues(flags).run(application -> {
                assertThat(application).hasFailed();
                assertThat(application.getStartupFailure()).hasMessage("TEAM_CONSULTATION_FLAGS_INVALID");
            });
        }
        verifyNoInteractions(em, metadata, secrets, transactions);
    }

    @Test void consultationRequiresThreeExplicitPositiveEnvelopes() {
        configured().withPropertyValues("easyshell.ai.team.consultation.enabled=true").run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasRootCauseMessage("TEAM_RUNTIME_CONFIGURATION_INVALID");
        });
        verifyNoInteractions(em, metadata, secrets);
    }

    @Test void consultationGraphHasOnlyWrapperPortsAndSharedInternalDelegates() {
        availableMetadata();
        withCounter().withPropertyValues("easyshell.ai.team.consultation.enabled=true",
                "easyshell.ai.team.consultation.operations-tokens=12000",
                "easyshell.ai.team.consultation.security-tokens=12000",
                "easyshell.ai.team.consultation.summary-tokens=24000").run(application -> {
            assertThat(application).hasNotFailed().hasSingleBean(ModelExecutionPolicy.class)
                    .hasSingleBean(TeamExecutionDependencies.Admission.class)
                    .hasSingleBean(TeamExecutionDependencies.ModelInputs.class).hasSingleBean(TrustedRequestResolver.class)
                    .hasSingleBean(DefaultTeamWorkerCandidates.Qualification.class)
                    .hasSingleBean(ModelTeamRegistrationProvider.class).hasSingleBean(ConsultationPolicy.class)
                    .doesNotHaveBean(TeamRuntimePolicy.class).doesNotHaveBean(TeamRuntimeInputs.class)
                    .doesNotHaveBean(RuntimeModelTeamRegistrationProvider.class);
            var delegates = application.getBean(TeamConsultationConfiguration.Delegates.class);
            assertThat(ReflectionTestUtils.getField(application.getBean(ConsultationAwareAdmission.class), "model"))
                    .isSameAs(delegates.policy());
            assertThat(ReflectionTestUtils.getField(application.getBean(PhaseAwareRuntimeInputs.class), "single"))
                    .isSameAs(delegates.single());
            assertThat(application.getBean(TeamExecutionDependencies.ModelInputs.class))
                    .isSameAs(application.getBean(TrustedRequestResolver.class));
            assertThat(application.getBean(ModelExecutionPolicy.class).enabled()).isTrue();
            assertThat(application.getBean(RuntimeTrustedCatalog.class)
                    .template(ProfessionalRegistration.TEMPLATE_REF).orElseThrow().nonSensitiveSystemPrompt())
                    .isEqualTo("You are the team coordinator. Answer using the supplied conversation only. You have no tools.")
                    .doesNotContain("DIRECT", "CONSULT", "resourceQuestion", "safetyQuestion");
            assertThat(ReflectionTestUtils.getField(application.getBean(BoundedTeamWorker.class), "consultationExpiry"))
                    .isSameAs(application.getBean(TeamConsultationExpiryCandidates.class));
            verifyNoInteractions(em, secrets);
        });
    }

    @Test void consultationRejectsExtraPublicPortsBeforeWorkersStart() {
        availableMetadata();
        var b3 = withCounter().withPropertyValues("easyshell.ai.team.consultation.enabled=true",
                "easyshell.ai.team.consultation.operations-tokens=12000",
                "easyshell.ai.team.consultation.security-tokens=12000",
                "easyshell.ai.team.consultation.summary-tokens=24000");
        b3.withBean("extraModelPolicy", ModelExecutionPolicy.class, () -> () -> true).run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasMessage("TEAM_RUNTIME_POLICY_AMBIGUOUS");
        });
        b3.withBean("extraConsultationPolicy", ConsultationPolicy.class, () -> () -> true).run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasMessage("TEAM_RUNTIME_CONSULTATION_POLICY_AMBIGUOUS");
        });
        verifyNoInteractions(em, secrets);
    }

    @Test void extraAcceptedHookPreventsStartupWithFixedCodeBeforeAnyWorkerScan() {
        availableMetadata();
        withCounter().withBean("otherAcceptedHook", TeamMessageAcceptedHook.class,
                () -> source -> new TeamMessageAcceptedHook.AcceptedWork(List.of("fabricated")))
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure()).hasMessage("TEAM_RUNTIME_ACCEPTED_HOOK_AMBIGUOUS");
                });
        verifyNoInteractions(em, secrets);
    }

    @Test void extraRegistrationPreventsStartupWithFixedCodeBeforeAnyWorkerScan() {
        availableMetadata();
        withCounter().withBean("otherRegistration", ModelTeamRegistrationProvider.class,
                () -> () -> new ModelTeamRegistrationProvider.CoordinatorRegistration("fake", "fake", "fake", "v1", "fake"))
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure()).hasMessage("TEAM_RUNTIME_REGISTRATION_AMBIGUOUS");
                });
        verifyNoInteractions(em, secrets);
    }

    private ApplicationContextRunner configured() {
        return context.withPropertyValues(enabled()).withPropertyValues(properties("http://127.0.0.1:1"));
    }
    private ApplicationContextRunner withCounter() {
        return configured().withBean(RuntimeTrustedCatalog.TokenCounter.class, () -> counter("http://127.0.0.1:1"));
    }
    private void availableMetadata() {
        var row = new AiTeamCredentialMetadata();
        row.setConfigKey(AiTeamCredentialWriter.OPENAI_KEY); row.setCredentialRef("synthetic-ref"); row.setCredentialVersion("v1");
        when(metadata.findById(AiTeamCredentialWriter.OPENAI_KEY)).thenReturn(Optional.of(row));
    }

    /** All production config beans, with DB ports mocked and only test-owned counter/secret supplied. */
    ApplicationContextRunner syntheticHttpGraph(String endpoint) {
        availableMetadata();
        when(secrets.resolveExact(new CredentialReference("synthetic-ref", "v1"))).thenReturn("synthetic-test-key");
        return context.withPropertyValues(enabled()).withPropertyValues(properties(endpoint))
                .withBean(RuntimeTrustedCatalog.TokenCounter.class, () -> counter(endpoint));
    }

    void verifySyntheticHttpBoundary() {
        verify(metadata).findById(AiTeamCredentialWriter.OPENAI_KEY);
        verifyNoMoreInteractions(metadata);
        verify(secrets).resolveExact(new CredentialReference("synthetic-ref", "v1"));
        verifyNoMoreInteractions(secrets);
        verifyNoInteractions(em);
    }
    static String[] enabled() {
        return new String[]{"easyshell.ai.team.enabled=true", "easyshell.ai.team.execution.enabled=true"};
    }
    static String[] properties(String endpoint) {
        String prefix = "easyshell.ai.team.execution.";
        return new String[]{prefix + "provider=openai", prefix + "model=synthetic-chat-v1", prefix + "base-url=" + endpoint,
                prefix + "chat-completions-path=/fixed/chat/completions", prefix + "credential-reference=synthetic-ref",
                prefix + "credential-version=v1", prefix + "counter-id=synthetic-only-v1",
                prefix + "counter-models=synthetic-chat-v1", prefix + "worker-id=test-worker",
                prefix + "execution-interval-ms=60000", prefix + "maintenance-interval-ms=60000", prefix + "lease-ms=300000"};
    }

    /** Test-only evidence for one exact synthetic endpoint/model/path, never production accounting. */
    static RuntimeTrustedCatalog.TokenCounter counter(String endpoint) {
        return new RuntimeTrustedCatalog.TokenCounter() {
            public String id() { return "synthetic-only-v1"; }
            public long upperBound(FixedModelConfiguration config, String system, List<TeamModelAdapter.Turn> turns) {
                if (!"synthetic-chat-v1".equals(config.model()) || !"openai".equals(config.provider())
                        || !endpoint.equals(config.baseUrl()) || !"/fixed/chat/completions".equals(config.chatCompletionsPath())) {
                    throw new IllegalArgumentException("SYNTHETIC_COUNTER_CONFIGURATION_MISMATCH");
                }
                return 200;
            }
        };
    }
}
