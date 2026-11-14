package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Boundary tests, not substitutes for main's real MySQL/transaction/provider integration gates. */
class TeamRuntimeInputsTest {
    private final EntityManager em = mock(EntityManager.class);
    private final RuntimeTrustedCatalog catalog = mock(RuntimeTrustedCatalog.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final SensitiveDataFilter filter = mock(SensitiveDataFilter.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-14T10:00:00Z"), ZoneOffset.UTC);
    private final MemoryStore store = new MemoryStore();
    private final AiTeamWorkItem work = new AiTeamWorkItem();
    private final AiChatMessage source = new AiChatMessage();
    private TeamRuntimePolicy policy;
    private TeamRuntimeInputs runtime;
    private FixedModelConfiguration config;
    private WorkRef ref;
    private RuntimeTrustedCatalog.TokenCounter counter;

    @BeforeEach @SuppressWarnings("unchecked") void setup() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(filter.filter(anyString())).thenAnswer(invocation -> invocation.<String>getArgument(0).replace("SECRET", "[masked]"));
        policy = new TeamRuntimePolicy(new TeamRuntimePolicy.Options(true, true, 10_000, 8_000, 1000, Duration.ofSeconds(60)),
                em, users, catalog, clock);
        runtime = new TeamRuntimeInputs(em, store, policy, catalog, filter,
                new ObjectMapper().registerModule(new JavaTimeModule()), clock, transactions);
        var unsigned = new FixedModelConfiguration("openai", "gpt-4o", "https://example.test", "/v1/chat/completions",
                0.2, 0.9, Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(30), 1, 1000,
                new CredentialReference("credential-slot", "v1"), "0".repeat(64));
        config = new FixedModelConfiguration(unsigned.provider(), unsigned.model(), unsigned.baseUrl(), unsigned.chatCompletionsPath(),
                unsigned.temperature(), unsigned.topP(), unsigned.connectTimeout(), unsigned.readTimeout(), unsigned.overallTimeout(),
                1, 1000, unsigned.credential(), FixedModelConfigurationDigest.compute(unsigned));
        counter = mock(RuntimeTrustedCatalog.TokenCounter.class);
        when(counter.id()).thenReturn("verified-test-counter-v1");
        when(counter.upperBound(any(), anyString(), anyList())).thenReturn(200L);
        when(catalog.configuration(anyString())).thenReturn(Optional.of(config));
        when(catalog.requireModelReadyRegistration()).thenReturn(ProfessionalRegistration.coordinator());
        when(catalog.credentialAvailable(any())).thenReturn(true);
        when(catalog.template(anyString())).thenReturn(Optional.of(new RuntimeTrustedCatalog.Template(
                TeamRuntimePolicy.COORDINATOR_TEMPLATE, "v1", "You are a tool-free coordinator.")));
        when(catalog.counter(any())).thenReturn(Optional.of(counter));
        // Do not invoke another mock after registering any(): counter.id() would consume its matcher.
        when(catalog.counter(any(), eq("verified-test-counter-v1"))).thenReturn(Optional.of(counter));

        String workId = UUID.nameUUIDFromBytes("team-root:session:reception".getBytes(StandardCharsets.UTF_8)).toString();
        ref = new WorkRef("session", "topic", workId);
        work.setId(workId); work.setRootWorkItemId(workId); work.setSessionId("session"); work.setTopicId("topic");
        work.setInitiatorUserId(7L); work.setExecutionOwnerId("speaker"); work.setCoordinatorParticipantId("speaker");
        work.setState(ExecutionState.QUEUED); work.setMaxModelCalls(1L); work.setMaxTokens(10_000L);
        work.setDeadlineAt(LocalDateTime.ofInstant(clock.instant().plusSeconds(60), ZoneOffset.UTC));
        when(em.find(AiTeamWorkItem.class, workId)).thenReturn(work);
        source.setId(10L); source.setSessionId("session"); source.setTopicId("topic"); source.setMessageSeq(1L);
        source.setKind(MessageKind.TEXT); source.setSenderKind(ActorKind.USER); source.setSenderUserId(7L);
        source.setInitiatorUserId(7L);
        source.setProvenanceType(ProvenanceType.USER_SUBMISSION); source.setReceptionOperationId("reception");
        source.setContent("SECRET request");
        when(em.find(AiChatMessage.class, 10L)).thenReturn(source);
        var reception = new AiTeamReceptionOperation(); reception.setId("reception"); reception.setSessionId("session");
        reception.setRequesterUserId(7L); reception.setStatus(ReceptionStatus.ACCEPTED); reception.setOperationType(OperationType.SEND_MESSAGE);
        reception.setApplyDeadlineAt(LocalDateTime.ofInstant(clock.instant().plusSeconds(30), ZoneOffset.UTC));
        when(em.find(AiTeamReceptionOperation.class, "reception")).thenReturn(reception);
        var session = new AiChatSession(); session.setId("session"); session.setTeamSchemaVersion(1);
        session.setTeamEnabledAt(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)); session.setLastMessageSeq(1L);
        when(em.find(AiChatSession.class, "session")).thenReturn(session);
        var topic = new AiTeamTopic(); topic.setId("topic"); topic.setSessionId("session");
        topic.setState(TopicState.OPEN); topic.setCoordinatorParticipantId("speaker");
        when(em.find(AiTeamTopic.class, "topic")).thenReturn(topic);
        var participant = new AiTeamParticipant(); participant.setId("speaker"); participant.setSessionId("session");
        participant.setKind(ParticipantKind.AGENT); participant.setState(ParticipantState.ACTIVE);
        participant.setAgentIdentityId(ProfessionalRegistration.IDENTITY_ID); participant.setAgentIdentityKind(IdentityKind.PROFESSIONAL);
        participant.setTemplateRef(TeamRuntimePolicy.COORDINATOR_TEMPLATE);
        when(em.find(AiTeamParticipant.class, "speaker")).thenReturn(participant);
        var identity = new AiTeamIdentity(); identity.setId(ProfessionalRegistration.IDENTITY_ID); identity.setKind(IdentityKind.PROFESSIONAL);
        identity.setState(IdentityState.ACTIVE); identity.setRegistrationKey(ProfessionalRegistration.REGISTRATION_KEY);
        identity.setTemplateRef(TeamRuntimePolicy.COORDINATOR_TEMPLATE);
        when(em.find(AiTeamIdentity.class, ProfessionalRegistration.IDENTITY_ID)).thenReturn(identity);
        TypedQuery<AiChatMessage> query = mock(TypedQuery.class);
        when(em.createQuery(anyString(), eq(AiChatMessage.class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query); when(query.setMaxResults(anyInt())).thenReturn(query);
        when(query.getResultList()).thenReturn(List.of(source));
    }
    @AfterEach void clearTransaction() { TransactionSynchronizationManager.clear(); }

    @Test void disabledPolicyHasNoDatabaseOrCatalogueEffects() {
        var disabled = new TeamRuntimePolicy(TeamRuntimePolicy.Options.disabled(), em, users, catalog, clock);
        clearInvocations(em, catalog, users);
        assertFalse(disabled.eligible(null, null, 7));
        assertThrows(RuntimeException.class, disabled::requireEnabled);
        verifyNoInteractions(em, catalog, users);
    }
    @Test void captureRequiresSendTransactionAndDoesNotStoreRawSecret() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        assertThrows(RuntimeException.class, () -> runtime.capture(ref, 10));
        assertNull(store.value);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var snapshot = runtime.capture(ref, 10);
        assertFalse(snapshot.inputJson().contains("SECRET"));
        assertEquals(1200, snapshot.reservedTokens());
        assertEquals(config.configurationDigest(), snapshot.configDigest());
        assertFalse(snapshot.configJson().contains("api-key"));
        assertEquals(1L, snapshot.messageCutoffSeq());
        assertEquals("verified-test-counter-v1", snapshot.tokenCounter());
    }
    @Test void unknownCounterAndWrongSourceFailBeforeInsert() {
        when(catalog.counter(any())).thenReturn(Optional.empty());
        assertThrows(RuntimeException.class, () -> runtime.capture(ref, 10));
        assertNull(store.value);
        when(catalog.counter(any())).thenReturn(Optional.of(counter));
        source.setSenderUserId(99L);
        assertThrows(RuntimeException.class, () -> runtime.capture(ref, 10));
        assertNull(store.value);
    }
    @Test void missingCredentialVersionAndLegacyIdentityRejectCapture() {
        when(catalog.credentialAvailable(any())).thenReturn(false);
        assertThrows(RuntimeException.class, () -> runtime.capture(ref, 10));
        assertNull(store.value);
        when(catalog.credentialAvailable(any())).thenReturn(true);
        var identity = em.find(AiTeamIdentity.class, ProfessionalRegistration.IDENTITY_ID);
        identity.setRegistrationKey("team.coordinator");
        assertThrows(RuntimeException.class, () -> runtime.capture(ref, 10));
        assertNull(store.value);
    }
    @Test void sourceWithoutInitiatorFailsBeforeSnapshotInsertRatherThanDbGuard() {
        source.setInitiatorUserId(null);
        assertThrows(RuntimeException.class, () -> runtime.capture(ref, 10));
        assertNull(store.value);
    }
    @Test void bindVerifiesSnapshotBeforeCallExistsAndRejectsTamperedReservation() {
        var snapshot = runtime.capture(ref, 10);
        running();
        var call = new CallRef(new RunRef(ref, "run"), "not-inserted");
        assertEquals(snapshot.id(), runtime.bind(call, snapshot.configurationRef(), snapshot.id(), snapshot.inputDigest(), 1200, 1000));
        verify(em, never()).find(AiTeamCall.class, "not-inserted");
        assertThrows(RuntimeException.class, () -> runtime.bind(call, snapshot.configurationRef(), snapshot.id(), snapshot.inputDigest(), 1199, 1000));
        assertThrows(RuntimeException.class, () -> runtime.bind(call, "wrong", snapshot.id(), snapshot.inputDigest(), 1200, 1000));
    }
    @Test void prepareReadsFixedSnapshotWithoutLatestConfigurationOrHistory() {
        var snapshot = runtime.capture(ref, 10); running();
        clearInvocations(catalog, em);
        when(catalog.configuration(anyString())).thenReturn(Optional.empty());
        var prepared = runtime.prepare(new Lease(new RunRef(ref, "run"), "worker", 1, 0, clock.instant().plusSeconds(30)));
        assertEquals(snapshot.inputDigest(), prepared.inputDigest());
        assertEquals(1200, prepared.reservedTokens());
        verify(catalog, never()).configuration(anyString());
        verify(catalog, never()).template(anyString());
        verify(em, never()).createQuery(anyString(), eq(AiChatMessage.class));
    }
    @Test void changedCounterVersionFailsClosed() {
        runtime.capture(ref, 10); running();
        when(catalog.counter(any(), anyString())).thenReturn(Optional.empty());
        assertThrows(RuntimeException.class, () -> runtime.prepare(new Lease(new RunRef(ref, "run"), "worker", 1, 0,
                clock.instant().plusSeconds(30))));
    }
    @Test @SuppressWarnings("unchecked") void secondTurnIncludesTrustedResultButExcludesForgedAndSystemResults() throws Exception {
        source.setMessageSeq(6L);
        em.find(AiChatSession.class, "session").setLastMessageSeq(6L);
        var prior = new AiTeamWorkItem(); prior.setId("prior-work"); prior.setSessionId("session"); prior.setTopicId("topic");
        prior.setScopeSnapshotId("prior-scope"); prior.setInitiatorUserId(7L);
        when(em.find(AiTeamWorkItem.class, "prior-work")).thenReturn(prior);
        var run = new AiTeamRun(); run.setId("prior-run"); run.setSessionId("session"); run.setTopicId("topic"); run.setWorkItemId("prior-work");
        when(em.find(AiTeamRun.class, "prior-run")).thenReturn(run);
        var call = new AiTeamCall(); call.setId("prior-call"); call.setSessionId("session"); call.setTopicId("topic");
        call.setWorkItemId("prior-work"); call.setRunId("prior-run"); call.setCallKind(CallKind.MODEL);
        call.setStatus(CallStatus.SUCCEEDED); call.setScopeSnapshotId("prior-scope"); call.setSpeakerParticipantId("speaker");
        call.setSpeakerAgentIdentityId(ProfessionalRegistration.IDENTITY_ID);
        when(em.find(AiTeamCall.class, "prior-call")).thenReturn(call);
        var answer = historicalResult(11L, 2L, "prior answer");
        answer.setProcessData("PRIVATE_REASONING_SENTINEL");
        var forgedSpeaker = historicalResult(12L, 3L, "forged speaker"); forgedSpeaker.setSenderParticipantId("other-speaker");
        var forgedChain = historicalResult(13L, 4L, "forged chain"); forgedChain.setWorkItemId("other-work");
        var system = historicalResult(14L, 5L, "system result"); system.setSenderKind(ActorKind.SYSTEM);
        var future = historicalResult(15L, 7L, "after cutoff");
        TypedQuery<AiChatMessage> query = em.createQuery("fixture", AiChatMessage.class);
        when(query.getResultList()).thenReturn(List.of(future, source, system, forgedChain, forgedSpeaker, answer));
        var snapshot = runtime.capture(ref, 10);
        var document = new ObjectMapper().readValue(snapshot.inputJson(), TeamRuntimeInputs.InputDocument.class);
        assertEquals(List.of(TeamModelAdapter.Role.ASSISTANT, TeamModelAdapter.Role.USER),
                document.turns().stream().map(TeamModelAdapter.Turn::role).toList());
        assertEquals("prior answer", document.turns().get(0).text());
        assertFalse(snapshot.inputJson().contains("forged"));
        assertFalse(snapshot.inputJson().contains("system result"));
        assertFalse(snapshot.inputJson().contains("after cutoff"));
        assertFalse(snapshot.inputJson().contains("PRIVATE_REASONING_SENTINEL"));
        assertEquals(6L, snapshot.messageCutoffSeq());
        verify(query).setParameter("cutoff", 6L);
    }
    private AiChatMessage historicalResult(long id, long seq, String content) {
        var m = new AiChatMessage(); m.setId(id); m.setMessageSeq(seq); m.setSessionId("session"); m.setTopicId("topic");
        m.setKind(MessageKind.RESULT); m.setSenderKind(ActorKind.AGENT); m.setProvenanceType(ProvenanceType.AGENT_RUN);
        m.setWorkItemId("prior-work"); m.setRunId("prior-run"); m.setCallId("prior-call");
        m.setSenderParticipantId("speaker"); m.setSenderAgentIdentityId(ProfessionalRegistration.IDENTITY_ID);
        m.setInitiatorUserId(7L); m.setContent(content); return m;
    }
    @Test void resolveConsumesExactFixedConfigurationAfterRenewalAndRejectsUnboundCall() {
        var snapshot = runtime.capture(ref, 10); running();
        work.setScopeSnapshotId("scope"); work.setScopeDigest("scope-digest"); work.setRevision(4L);
        var lease = new Lease(new RunRef(ref, "run"), "worker", 1, 0, clock.instant().plusSeconds(30));
        var callRef = new CallRef(lease.run(), "call");
        var call = new AiTeamCall(); call.setId("call"); call.setSessionId("session"); call.setTopicId("topic");
        call.setWorkItemId(work.getId()); call.setRunId("run"); call.setCallKind(CallKind.MODEL); call.setStatus(CallStatus.RUNNING);
        call.setSettlementState(SettlementState.RESERVED); call.setAdmissionFence(1L); call.setRequestDigest(snapshot.inputDigest());
        call.setReservedTokens(1200L); call.setReservationId("reservation"); call.setSpeakerParticipantId("speaker");
        call.setSpeakerAgentIdentityId(ProfessionalRegistration.IDENTITY_ID);
        when(em.find(AiTeamCall.class, "call")).thenReturn(call);
        var permit = new ModelPermit(callRef, new Speaker("speaker", ProfessionalRegistration.IDENTITY_ID),
                new NoResourceScope("scope", 1, "scope-digest", clock.instant(), "session", new Initiator("7", "127.0.0.1")),
                lease, 0, new Reservation("reservation", 1200), snapshot.configurationRef(), snapshot.id(), snapshot.inputDigest(),
                1000, work.getDeadlineAt().toInstant(ZoneOffset.UTC));
        assertThrows(RuntimeException.class, () -> runtime.resolve(permit));
        store.boundId = snapshot.id();
        when(catalog.configuration(anyString())).thenReturn(Optional.empty());
        clearInvocations(catalog);
        var request = runtime.resolve(permit);
        assertEquals(config, request.fixedConfiguration());
        assertEquals(1000, request.maxOutputTokens());
        assertEquals(Duration.ofSeconds(30), request.limits().timeout());
        verify(catalog, never()).configuration(anyString());
        verify(catalog, never()).template(anyString());
        call.setAdmissionFence(2L);
        assertThrows(RuntimeException.class, () -> runtime.resolve(permit));
    }
    private void running() {
        work.setState(ExecutionState.RUNNING); work.setActiveRunId("run"); work.setFenceToken(1L); work.setLeaseOwnerId("worker");
        work.setLeaseExpiresAt(LocalDateTime.ofInstant(clock.instant().plusSeconds(30), ZoneOffset.UTC));
        var run = new AiTeamRun(); run.setId("run"); run.setSessionId("session"); run.setTopicId("topic");
        run.setWorkItemId(work.getId()); run.setState(ExecutionState.RUNNING); when(em.find(AiTeamRun.class, "run")).thenReturn(run);
    }
    /** Test-only fixture; no memory store exists in main sources. */
    private static final class MemoryStore implements RuntimeInputStore {
        InputSnapshot value;
        String boundId;
        public void insert(InputSnapshot snapshot) { value = snapshot; }
        public Optional<InputSnapshot> findByWork(WorkRef work) { return Optional.ofNullable(value).filter(s -> s.work().equals(work)); }
        public Optional<InputSnapshot> findById(String id) { return Optional.ofNullable(value).filter(s -> s.id().equals(id)); }
        public Optional<String> boundInputId(CallRef call) { return Optional.ofNullable(boundId); }
    }
}
