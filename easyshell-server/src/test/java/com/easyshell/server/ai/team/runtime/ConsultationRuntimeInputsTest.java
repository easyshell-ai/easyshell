package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase;
import com.easyshell.server.ai.team.entity.TeamTypes.MissingReason;
import com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.util.*;
import static com.easyshell.server.ai.team.runtime.ConsultationCaptureAuthority.*;
import static com.easyshell.server.ai.team.runtime.ConsultationInputStore.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConsultationRuntimeInputsTest {
    private final WorkRef root = new WorkRef("session", "topic", "root");
    private final WorkRef resource = new WorkRef("session", "topic", "resource-child");
    private final WorkRef safety = new WorkRef("session", "topic", "safety-child");
    private final Source source = new Source(1, 4, "coordinator", ProfessionalRegistration.IDENTITY_ID);
    private final RuntimeTrustedCatalog catalog = mock(RuntimeTrustedCatalog.class);
    private final ConsultationCaptureAuthority authority = mock(ConsultationCaptureAuthority.class);
    private final ConsultationInputStore store = mock(ConsultationInputStore.class);
    private ConsultationRuntimeInputs inputs;
    private PhaseInput planning;
    private StageSource stage;
    @BeforeEach void setup() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var counter = mock(RuntimeTrustedCatalog.TokenCounter.class);
        when(counter.id()).thenReturn("fixture-v1"); when(counter.upperBound(any(), anyString(), anyList())).thenReturn(100L);
        var c = new FixedModelConfiguration("openai", "gpt-4o", "https://example.test", "/v1/chat/completions", 0.2, 0.9,
                Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(20), 1, 1000,
                new CredentialReference("fixture", "v1"), "0".repeat(64));
        var config = new FixedModelConfiguration(c.provider(), c.model(), c.baseUrl(), c.chatCompletionsPath(), c.temperature(), c.topP(),
                c.connectTimeout(), c.readTimeout(), c.overallTimeout(), 1, 1000, c.credential(), FixedModelConfigurationDigest.compute(c));
        when(catalog.configuration(anyString())).thenReturn(Optional.of(config));
        when(catalog.template(anyString())).thenAnswer(i -> Optional.of(new RuntimeTrustedCatalog.Template(i.getArgument(0), "v1", "Safe role")));
        when(catalog.counter(any())).thenReturn(Optional.of(counter)); when(catalog.counter(any(), anyString())).thenReturn(Optional.of(counter));
        when(catalog.credentialAvailable(any())).thenReturn(true);
        when(store.find(any(), any())).thenReturn(Optional.empty());
        when(authority.planning(root, 1)).thenReturn(new PlanningSource(source,
                List.of(new TeamModelAdapter.Turn(TeamModelAdapter.Role.USER, "frozen root user")), 10_000));
        inputs = new ConsultationRuntimeInputs(new ConsultationRuntimePolicy(() -> true, true), catalog, authority, store,
                new SensitiveDataFilter(), new ObjectMapper().findAndRegisterModules(), Clock.systemUTC(),
                new TeamRuntimePolicy.Options(true, true, 10_000, 8000, 1000, Duration.ofSeconds(30)), manager);
        planning = inputs.capturePlanning(root, 1);
        when(store.find(root, ModelPhase.PLANNING)).thenReturn(Optional.of(planning));
        when(store.findRootWork(planning.snapshot().id(), root.sessionId(), root.topicId())).thenReturn(Optional.of(root));
        stage = new StageSource(ModelPhase.PLANNING, planning.snapshot().id(), null, null);
    }
    @AfterEach void clear() { TransactionSynchronizationManager.clear(); }
    @Test void expertInputContainsOnlyFrozenI0AndItsOwnQuestion() {
        var command = new ExpertInput(root, resource, ExpertSlot.RESOURCE,
                new Speaker("resource-seat", ProfessionalRegistration.operations().identityId()), "resource-q", "20", "own question",
                "decision-digest", stage, planningCall());
        when(authority.expert(command)).thenReturn(new ExpertSource(root, source, Expert.OPERATIONS, "resource-seat",
                ProfessionalRegistration.operations().identityId(), "own question", 5000));
        String originalI0 = planning.snapshot().inputJson();
        var input = inputs.captureExpert(command);
        assertEquals(ModelPhase.EXPERT, input.phase()); assertEquals(planning.snapshot().id(), input.rootInputId());
        assertEquals("planning-call", input.sourcePlanningCallId()); assertEquals("decision-digest", input.sourceDecisionDigest());
        assertTrue(input.snapshot().inputJson().contains("frozen root user")); assertTrue(input.snapshot().inputJson().contains("own question"));
        assertFalse(input.snapshot().inputJson().contains("safety-child"));
        verify(authority, never()).summary(any());
        assertEquals(originalI0, planning.snapshot().inputJson());
        when(store.find(resource, ModelPhase.EXPERT)).thenReturn(Optional.of(input));
        assertEquals(input, inputs.verified(resource, ModelPhase.EXPERT));
        assertFalse(inputs.document(input).systemPrompt().contains("Return exactly one JSON object"));
        assertTrue(inputs.document(planning).systemPrompt().contains("Return exactly one JSON object"));
        verify(store, never()).find(resource, ModelPhase.SUMMARY);
    }
    @Test void summaryHasTwoFixedSlotsAndTruthfulUnknownWithoutInventedAnswer() {
        var resourceEvidence = new ExpertEvidence(ExpertSlot.RESOURCE, "resource-q", "30", null);
        var safetyEvidence = new ExpertEvidence(ExpertSlot.SAFETY, "safety-q", null, MissingReason.REMOTE_UNKNOWN);
        var command = new SummaryInput(root, "decision-digest", resourceEvidence, safetyEvidence, stage,
                planningCall(), new RootAdvanceGuard(root, 0, 0));
        when(authority.summary(command)).thenReturn(new SummarySource(source,
                new Slot(Expert.OPERATIONS, resource, "resource-seat", ProfessionalRegistration.operations().identityId(), "resource question",
                        "resource-q", TerminalOutcome.SUCCEEDED, new Reply("30", "resource-run", "resource-model", "real answer"), null),
                new Slot(Expert.SECURITY, safety, "safety-seat", ProfessionalRegistration.security().identityId(), "safety question",
                        "safety-q", TerminalOutcome.UNKNOWN, null, MissingReason.REMOTE_UNKNOWN), 5000));
        var result = inputs.captureSummary(command);
        assertEquals(ModelPhase.SUMMARY, result.phase()); assertEquals(30L, result.slot1().replyMessageId());
        assertNull(result.slot2().replyMessageId()); assertEquals(MissingReason.REMOTE_UNKNOWN, result.slot2().missingReason());
        assertTrue(result.snapshot().inputJson().contains("real answer"));
        assertTrue(result.snapshot().inputJson().contains("REMOTE_UNKNOWN"));
        assertTrue(result.snapshot().inputJson().contains("frozen root user"));
        when(store.find(root, ModelPhase.SUMMARY)).thenReturn(Optional.of(result));
        assertEquals(result, inputs.verified(root, ModelPhase.SUMMARY));
        assertFalse(inputs.document(result).systemPrompt().contains("Return exactly one JSON object"));
    }
    @Test void changedCutoffFailsBeforePhaseInsert() {
        var command = new ExpertInput(root, resource, ExpertSlot.RESOURCE,
                new Speaker("resource-seat", ProfessionalRegistration.operations().identityId()), "resource-q", "20", "question", "decision-digest", stage, planningCall());
        when(authority.expert(command)).thenReturn(new ExpertSource(root, new Source(1, 5, "coordinator", ProfessionalRegistration.IDENTITY_ID),
                Expert.OPERATIONS, "resource-seat", ProfessionalRegistration.operations().identityId(), "question", 5000));
        clearInvocations(store);
        assertThrows(RuntimeException.class, () -> inputs.captureExpert(command));
        verify(store, never()).insert(any());
    }
    @Test void latestTemplatesAndModelConfigurationCannotReplaceFrozenDescriptors() {
        var command = new ExpertInput(root, resource, ExpertSlot.RESOURCE,
                new Speaker("resource-seat", ProfessionalRegistration.operations().identityId()), "resource-q", "20", "own question",
                "decision-digest", stage, planningCall());
        when(authority.expert(command)).thenReturn(new ExpertSource(root, source, Expert.OPERATIONS, "resource-seat",
                ProfessionalRegistration.operations().identityId(), "own question", 5000));
        when(catalog.template(anyString())).thenReturn(Optional.of(new RuntimeTrustedCatalog.Template("changed", "v9", "LATEST_TEMPLATE_SENTINEL")));
        when(catalog.configuration(anyString())).thenReturn(Optional.empty());
        clearInvocations(catalog);
        var result = inputs.captureExpert(command);
        assertEquals("Safe role", inputs.document(result).systemPrompt());
        assertEquals(planning.snapshot().configJson(), result.snapshot().configJson());
        assertFalse(result.snapshot().inputJson().contains("LATEST_TEMPLATE_SENTINEL"));
        verify(catalog, never()).template(anyString()); verify(catalog, never()).configuration(anyString());
        when(catalog.credentialAvailable(any())).thenReturn(false);
        assertThrows(RuntimeException.class, () -> inputs.captureExpert(command));
    }
    @Test void boundExpertInheritsExactFactsCaptureAndFrozenDescriptorsWithoutLatestLookups() {
        var scope = com.easyshell.server.ai.team.execution.contract.BoundScopeSnapshot.root(root,
                new com.easyshell.server.ai.resource.ResourceScope("binding", com.easyshell.server.ai.resource.ResourceType.CLUSTER,
                        "1", 0, 7L, "192.0.2.7", List.of(), 1), "capture", Instant.parse("2026-11-14T00:00:00Z"));
        var facts = new com.easyshell.server.ai.team.execution.contract.FrozenBoundFacts(1, scope.captureId(),
                scope.capturedAt().toString(), scope.capabilityDigest(), scope.profile(), "COMPLETE", List.of(),
                new com.easyshell.server.ai.team.execution.contract.FrozenBoundFacts.Stats(0, 0, 0, 0, null, null, null),
                new com.easyshell.server.ai.team.execution.contract.FrozenBoundFacts.ClusterFact("1", "cluster", null, 0, List.of()));
        var canonical = com.easyshell.server.ai.team.execution.contract.BoundCapture.canonicalFactsJson(facts);
        var capture = com.easyshell.server.ai.team.execution.contract.BoundCapture.verified(scope, facts, canonical,
                1, 4, "filtered current user", com.easyshell.server.ai.team.execution.contract.BoundCapture.digestCanonicalFacts(canonical));
        when(store.find(root, ModelPhase.PLANNING)).thenReturn(Optional.empty());
        planning = inputs.capturePlanning(root, 1, capture);
        assertEquals(3, planning.snapshot().inputSchemaVersion());
        assertFalse(inputs.document(planning).turns().get(0).text().contains("192.0.2.7"));
        assertFalse(inputs.document(planning).turns().get(0).text().contains("frozen root user"));
        when(store.find(root, ModelPhase.PLANNING)).thenReturn(Optional.of(planning));
        when(store.findRootWork(planning.snapshot().id(), root.sessionId(), root.topicId())).thenReturn(Optional.of(root));
        stage = new StageSource(ModelPhase.PLANNING, planning.snapshot().id(), null, null);
        var command = new ExpertInput(root, resource, ExpertSlot.RESOURCE,
                new Speaker("resource-seat", ProfessionalRegistration.operations().identityId()), "resource-q", "20", "own question",
                "decision-digest", stage, planningCall());
        when(authority.expert(command)).thenReturn(new ExpertSource(root, source, Expert.OPERATIONS, "resource-seat",
                ProfessionalRegistration.operations().identityId(), "own question", 5000));
        when(catalog.configuration(anyString())).thenReturn(Optional.empty());
        when(catalog.template(anyString())).thenReturn(Optional.empty());
        clearInvocations(catalog);
        var expert = inputs.captureExpert(command);
        assertEquals(3, expert.snapshot().inputSchemaVersion());
        assertEquals(inputs.boundEnvelope(planning).facts(), inputs.boundEnvelope(expert).facts());
        assertEquals(capture.asCaptureRef(), inputs.boundEnvelope(expert).captureRef());
        assertEquals(canonical, inputs.boundEnvelope(expert).filteredFactsJson());
        when(store.find(resource, ModelPhase.EXPERT)).thenReturn(Optional.of(expert));
        assertEquals(expert, inputs.verified(resource, ModelPhase.EXPERT));
        var resourceEvidence = new ExpertEvidence(ExpertSlot.RESOURCE, "resource-q", null, MissingReason.FAILED);
        var safetyEvidence = new ExpertEvidence(ExpertSlot.SAFETY, "safety-q", null, MissingReason.REMOTE_UNKNOWN);
        var summaryCommand = new SummaryInput(root, "decision-digest", resourceEvidence, safetyEvidence, stage,
                planningCall(), new RootAdvanceGuard(root, 0, 0));
        when(authority.summary(summaryCommand)).thenReturn(new SummarySource(source,
                new Slot(Expert.OPERATIONS, resource, "resource-seat", ProfessionalRegistration.operations().identityId(), "resource question",
                        "resource-q", TerminalOutcome.FAILED, null, MissingReason.FAILED),
                new Slot(Expert.SECURITY, safety, "safety-seat", ProfessionalRegistration.security().identityId(), "safety question",
                        "safety-q", TerminalOutcome.UNKNOWN, null, MissingReason.REMOTE_UNKNOWN), 5000));
        var summary = inputs.captureSummary(summaryCommand);
        assertEquals(3, summary.snapshot().inputSchemaVersion());
        assertEquals(capture.asCaptureRef(), inputs.boundEnvelope(summary).captureRef());
        assertEquals(canonical, inputs.boundEnvelope(summary).filteredFactsJson());
        when(store.find(root, ModelPhase.SUMMARY)).thenReturn(Optional.of(summary));
        assertEquals(summary, inputs.verified(root, ModelPhase.SUMMARY));
        verify(catalog, never()).template(anyString()); verify(catalog, never()).configuration(anyString());
    }
    @Test void unknownContextVersionAndLegacyBareDocumentAreRejected() {
        var s = planning.snapshot();
        for (String payload : List.of("{\"contextVersion\":99,\"document\":null,\"planning\":null}",
                "{\"systemPrompt\":\"legacy\",\"turns\":[]}")) {
            var changed = new RuntimeInputStore.InputSnapshot(s.id(), s.sessionId(), s.topicId(), s.workItemId(), s.sourceMessageId(),
                    s.messageCutoffSeq(), s.speakerParticipantId(), s.speakerAgentIdentityId(), s.templateRef(), s.templateVersion(),
                    s.configSchemaVersion(), s.configJson(), s.inputSchemaVersion(), payload, s.inputDigest(), s.configDigest(), s.tokenCounter(),
                    s.inputTokenCount(), s.maxInputTokens(), s.maxOutputTokens(), s.timeoutMillis(), s.createdAt());
            var invalid = new PhaseInput(planning.phase(), null, null, null, null, null, null, changed);
            assertThrows(RuntimeException.class, () -> inputs.document(invalid));
        }
    }
    @Test void historicalPlanningCallMustBelongToRootEvenWhenAuthorityReturnsSource() {
        var command = new ExpertInput(root, resource, ExpertSlot.RESOURCE,
                new Speaker("resource-seat", ProfessionalRegistration.operations().identityId()), "resource-q", "20", "question",
                "decision-digest", stage, new CallRef(new RunRef(resource, "wrong-run"), "planning-call"));
        when(authority.expert(command)).thenReturn(new ExpertSource(root, source, Expert.OPERATIONS, "resource-seat",
                ProfessionalRegistration.operations().identityId(), "question", 5000));
        clearInvocations(store);
        assertThrows(RuntimeException.class, () -> inputs.captureExpert(command));
        verify(store, never()).insert(any());
    }
    private CallRef planningCall() { return new CallRef(new RunRef(root, "planning-run"), "planning-call"); }
}
