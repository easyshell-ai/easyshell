package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.model.TeamBudgetMode;
import com.easyshell.server.ai.team.model.InputCountStatus;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.service.TeamTranscriptAppender;
import com.easyshell.server.ai.team.service.TeamExecutionLifecycleEvents;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionDependencies.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** State accounting evidence only; mocked transactions do not establish DB atomicity/constraints. */
class TeamExecutionSettlementTest {
    private final Instant now = Instant.parse("2026-11-14T00:00:00Z");
    private final AiTeamWorkItem work = new AiTeamWorkItem();
    private final AiTeamRun run = new AiTeamRun();
    private final AiTeamCall call = new AiTeamCall();
    private final AiTeamCallRepository calls = mock(AiTeamCallRepository.class);
    private final TeamTranscriptAppender appender = mock(TeamTranscriptAppender.class);
    private final LifecycleEvents events = spy(new TeamExecutionLifecycleEvents(appender));
    private final CallRef ref = new CallRef(new RunRef(new WorkRef("s", "t", "w"), "r"), "c");
    private DefaultTeamExecutionService service;

    @BeforeEach void setup() throws Exception {
        var em = mock(EntityManager.class);
        var sessions = mock(AiChatSessionRepository.class);
        var works = mock(AiTeamWorkItemRepository.class);
        var runs = mock(AiTeamRunRepository.class);
        var admission = mock(Admission.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
        var s = new AiChatSession(); s.setId("s"); s.setTeamEnabledAt(local(now)); s.setTeamSchemaVersion(1);
        var t = new AiTeamTopic(); t.setId("t"); t.setSessionId("s"); t.setState(TopicState.OPEN); t.setCoordinatorParticipantId("p");
        var participant = new AiTeamParticipant(); participant.setSessionId("s"); participant.setKind(ParticipantKind.AGENT);
        participant.setState(ParticipantState.ACTIVE); participant.setAgentIdentityKind(IdentityKind.PROFESSIONAL); participant.setAgentIdentityId("i");
        var identity = new AiTeamIdentity(); identity.setKind(IdentityKind.PROFESSIONAL); identity.setState(IdentityState.ACTIVE);
        when(em.find(AiTeamParticipant.class, "p")).thenReturn(participant);
        when(em.find(AiTeamIdentity.class, "i")).thenReturn(identity);
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(s));
        when(em.find(eq(AiTeamTopic.class), eq("t"), any(jakarta.persistence.LockModeType.class))).thenReturn(t);
        when(admission.requireCoordinator(s, t, 1)).thenReturn(new Speaker("p", "i"));
        work.setId("w"); work.setRootWorkItemId("w"); work.setSessionId("s"); work.setTopicId("t");
        work.setInitiatorUserId(1L); work.setState(ExecutionState.RUNNING); work.setActiveRunId("r");
        work.setLeaseOwnerId("worker"); work.setLeaseExpiresAt(local(now.plusSeconds(30))); work.setFenceToken(1L);
        work.setScopeSnapshotId("scope"); work.setReservedTokens(100L); work.setReservedModelCalls(1L);
        String scope = "{\"schemaVersion\":1,\"capability\":\"MODEL_ONLY_NO_RESOURCES\",\"sessionId\":\"s\",\"initiator\":{\"userId\":\"1\",\"sourceIp\":\"127.0.0.1\"},\"hosts\":[],\"toolsAllowed\":false,\"resourceDiscoveryAllowed\":false}";
        work.setScopeSchemaVersion(1); work.setScopeCapturedAt(local(now)); work.setScopeSnapshotJson(scope);
        work.setScopeDigest(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8))));
        work.setCallsAdmittedTotal(1L); work.setMaxTokens(100L); work.setDeadlineAt(local(now.plusSeconds(60)));
        run.setId("r"); run.setSessionId("s"); run.setTopicId("t"); run.setWorkItemId("w"); run.setState(ExecutionState.RUNNING);
        call.setId("c"); call.setSessionId("s"); call.setTopicId("t"); call.setWorkItemId("w"); call.setRunId("r");
        call.setCallKind(CallKind.MODEL); call.setStatus(CallStatus.RUNNING); call.setScopeSnapshotId("scope");
        call.setAdmissionFence(1L); call.setReservedModelCalls(1L); call.setReservedTokens(100L);
        call.setSettlementState(SettlementState.RESERVED); call.setUsageStatus(UsageStatus.UNKNOWN);
        when(works.findBySessionIdAndId("s", "w")).thenReturn(Optional.of(work));
        when(works.findBySessionIdAndIdForUpdate("s", "w")).thenReturn(Optional.of(work));
        when(runs.findBySessionIdAndIdForUpdate("s", "r")).thenReturn(Optional.of(run));
        when(calls.findBySessionIdAndIdForUpdate("s", "c")).thenReturn(Optional.of(call));
        when(calls.findBySessionIdAndRunIdOrderByCreatedAtAscIdAsc("s", "r")).thenReturn(List.of(call));
        when(appender.append(any())).thenAnswer(i -> {
            assertEquals(CallStatus.SUCCEEDED, call.getStatus());
            assertNotNull(call.getFinishedAt());
            assertEquals(ExecutionState.RUNNING, work.getState());
            assertEquals(ExecutionState.RUNNING, run.getState());
            assertEquals(0L, call.getRevision());
            return new TeamTranscriptAppender.AppendResult("message", "1", new TeamTranscriptAppender.EventReceipt("event", "1"));
        });
        service = new DefaultTeamExecutionService(em, sessions, works, runs, calls, mock(LiteUserAccess.class),
                admission, mock(ModelInputs.class), events, appender, new ObjectMapper(), Clock.fixed(now, ZoneOffset.UTC), manager);
    }

    @Test void answerUnknownUsageConsumesCallButRetainsTokensThenSettlesDebtExactlyOnce() {
        var result = service.commitResult(new CommitResult(ref, lease(), 0, new AnswerUnknownUsage("answer")));
        assertEquals(ExecutionOutcome.COMPLETED, result.outcome());
        assertEquals(SettlementState.RESERVED, call.getSettlementState());
        assertEquals(UsageStatus.UNKNOWN, call.getUsageStatus());
        assertEquals(1L, call.getSettlementRevision());
        assertEquals(1L, call.getSettledModelCalls());
        assertEquals(0L, work.getReservedModelCalls());
        assertEquals(1L, work.getConsumedModelCalls());
        assertEquals(100L, work.getReservedTokens());
        verify(appender).appendEvent(argThat(e -> e.payload() instanceof TeamTranscriptAppender.WorkItemChanged));
        verify(appender).appendEvent(argThat(e -> e.payload() instanceof TeamTranscriptAppender.RunChanged));
        verify(appender).appendEvent(argThat(e -> e.payload() instanceof TeamTranscriptAppender.CallChanged));
        var order = inOrder(calls, appender);
        order.verify(calls).saveAndFlush(call); order.verify(appender).append(any());

        service.reconcileUsage(new ReconcileUsage(ref, 1, 0, new Usage(120, 30, true)));
        assertEquals(UsageStatus.REPORTED, call.getUsageStatus());
        assertEquals(SettlementState.SETTLED, call.getSettlementState());
        assertEquals(2L, call.getSettlementRevision());
        assertEquals(150L, work.getConsumedTokens());
        assertEquals("USAGE_EXCEEDS_RESERVATION", call.getErrorReason());
        assertEquals(0L, work.getReservedTokens());
        assertEquals(1L, work.getConsumedModelCalls());
        assertThrows(RuntimeException.class, () -> service.reconcileUsage(new ReconcileUsage(ref, 1, 0, new Usage(120, 30, true))));
        verify(appender, times(1)).append(any());
    }

    @Test void ambiguousRemoteResultRetainsAllReservationsAndWritesNoAnswer() {
        var result = service.commitResult(new CommitResult(ref, lease(), 0, new Uncertain("RESPONSE_LOST")));
        assertEquals(ExecutionOutcome.UNKNOWN, result.outcome());
        assertEquals(CallStatus.UNKNOWN, call.getStatus());
        assertEquals(0L, call.getSettledModelCalls());
        assertEquals(0L, call.getSettlementRevision());
        assertEquals(1L, work.getReservedModelCalls());
        assertEquals(100L, work.getReservedTokens());
        verify(appender, never()).append(any());
    }

    @Test void reportedAnswerSettlesActualDebtAndAppendsOnlyOnce() {
        work.setMaxTokens(200L);
        service.commitResult(new CommitResult(ref, lease(), 0, new Answer("answer", new Usage(110, 20, true))));
        assertEquals(CallStatus.SUCCEEDED, call.getStatus());
        assertEquals(UsageStatus.REPORTED, call.getUsageStatus());
        assertEquals(SettlementState.SETTLED, call.getSettlementState());
        assertEquals(130L, work.getConsumedTokens());
        assertEquals("USAGE_EXCEEDS_RESERVATION", call.getErrorReason());
        assertEquals(0L, work.getReservedTokens());
        assertEquals(1L, work.getConsumedModelCalls());
        assertThrows(RuntimeException.class, () -> service.commitResult(new CommitResult(ref, lease(), 0,
                new Answer("answer", new Usage(110, 20, true)))));
        verify(appender, times(1)).append(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "MODEL_TRUNCATED,MODEL_TRUNCATED", "MODEL_EMPTY_RESPONSE,MODEL_EMPTY_RESPONSE",
            "provider-secret-arbitrary,MODEL_FAILED", "MODEL_TRUNCATED-provider-secret,MODEL_FAILED"
    })
    void knownFailurePersistsOnlyWhitelistedReasonAndSettlesActualOverage(String supplied, String expected) {
        var result = service.commitResult(new CommitResult(ref, lease(), 0,
                new KnownFailure(supplied, new Usage(110, 20, true))));

        assertEquals(ExecutionOutcome.FAILED, result.outcome());
        assertEquals(CallStatus.FAILED, call.getStatus());
        assertEquals(expected, call.getErrorReason());
        assertEquals(UsageStatus.REPORTED, call.getUsageStatus());
        assertEquals(SettlementState.SETTLED, call.getSettlementState());
        assertEquals(130L, call.getSettledTokens());
        assertTrue(call.getSettledTokens() > call.getReservedTokens(), "Overage remains derivable independently of failure reason");
        assertEquals(130L, work.getConsumedTokens());
        assertEquals(0L, work.getReservedTokens());
        assertEquals(0L, work.getReservedModelCalls());
        assertEquals(1L, work.getConsumedModelCalls());
        assertThrows(RuntimeException.class, () -> service.commitResult(new CommitResult(ref, lease(), 0,
                new KnownFailure(supplied, new Usage(110, 20, true)))));
        verify(appender, never()).append(any());
    }

    @Test void lateOverReservationSettlementPreservesExistingErrorReason() {
        service.commitResult(new CommitResult(ref, lease(), 0, new AnswerUnknownUsage("answer")));
        call.setErrorReason("EXISTING_REASON");

        service.reconcileUsage(new ReconcileUsage(ref, 1, 0, new Usage(120, 30, true)));

        assertEquals("EXISTING_REASON", call.getErrorReason());
        assertEquals(150L, call.getSettledTokens());
        assertEquals(150L, work.getConsumedTokens());
        assertEquals(SettlementState.SETTLED, call.getSettlementState());
    }

    @Test void usageAtReservationDoesNotSetOverReservationReason() {
        service.commitResult(new CommitResult(ref, lease(), 0, new Answer("answer", new Usage(80, 20, true))));

        assertNull(call.getErrorReason());
        assertEquals(100L, work.getConsumedTokens());
    }

    @Test void staleWorkerCannotAppendOrSettle() {
        work.setFenceToken(2L);
        assertThrows(RuntimeException.class, () -> service.commitResult(new CommitResult(ref, lease(), 0, new AnswerUnknownUsage("answer"))));
        assertEquals(0L, work.getConsumedModelCalls());
        verifyNoInteractions(appender, events);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"commit", "claim", "renew", "admitCall", "usage", "cancel"})
    void freshRunBoundaryRejectsAmbientTransactionBeforeAnyLedgerAccess(String operation) {
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(RuntimeException.class, () -> {
                switch (operation) {
                    case "commit" -> service.commitResult(new CommitResult(ref, lease(), 0, new AnswerUnknownUsage("answer")));
                    case "claim" -> service.claim(new Claim(ref.run().work(), 0, "worker", Duration.ofSeconds(10)));
                    case "renew" -> service.renew(new Renew(lease(), Duration.ofSeconds(10)));
                    case "admitCall" -> service.admitCall(new AdmitCall(lease(), "model", "input", "digest", 100, 20));
                    case "usage" -> service.reconcileUsage(new ReconcileUsage(ref, 0, 0, new Usage(1, 1, true)));
                    case "cancel" -> service.expireOrCancel(new ExpireOrCancel(ref.run().work(), 0,
                            StopReason.LEASE_EXPIRED, new ExpiryScan("scanner")));
                    default -> throw new AssertionError(operation);
                }
            });
            verifyNoInteractions(appender, events);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test void cancellationAttributesActualUserRatherThanInitiator() {
        service.expireOrCancel(new ExpireOrCancel(ref.run().work(), 0, StopReason.CANCEL_REQUESTED,
                new UserCancellation(new Initiator("2", "127.0.0.2"))));
        verify(events).append(eq(work), eq(run), eq(call), eq(new UserLifecycleActor(2)));
    }

    @Test void trustedNotSentFailureConsumesAdmissionButReleasesTokensWithoutProviderUsage() {
        var result = service.commitResult(new CommitResult(ref, lease(), 0, new NotSentFailure("MODEL_FACTORY_UNAVAILABLE")));
        assertEquals(ExecutionOutcome.FAILED, result.outcome());
        assertEquals(ExecutionState.FINISHED, run.getState());
        assertEquals(CallStatus.FAILED, call.getStatus());
        assertEquals(SettlementState.SETTLED, call.getSettlementState());
        assertEquals(UsageStatus.NOT_SENT, call.getUsageStatus());
        assertEquals(1L, call.getSettledModelCalls());
        assertEquals(0L, call.getSettledTokens());
        assertEquals(1L, call.getSettlementRevision());
        assertEquals(0L, call.getUsageRevision());
        assertEquals("{\"status\":\"NOT_SENT\"}", call.getUsageJson());
        assertEquals(1L, work.getCallsAdmittedTotal());
        assertEquals(1L, work.getConsumedModelCalls());
        assertEquals(0L, work.getReservedModelCalls());
        assertEquals(0L, work.getReservedTokens());
        assertEquals(0L, work.getConsumedTokens());
        assertNotNull(call.getFinishedAt());
        assertThrows(RuntimeException.class, () -> service.commitResult(new CommitResult(ref, lease(), 0,
                new NotSentFailure("MODEL_FACTORY_UNAVAILABLE"))));
        verify(appender, never()).append(any());
    }

    @Test void actualUsageRecordsFullConsumptionWithoutZeroReservationOverage() {
        actualUsage();
        service.commitResult(new CommitResult(ref, lease(), 0, new Answer("answer", new Usage(120,30,true))));
        assertEquals(150L, work.getConsumedTokens());
        assertEquals(150L, call.getSettledTokens());
        assertEquals(0L, work.getReservedTokens());
        assertNull(call.getErrorReason());
        assertEquals(UsageStatus.REPORTED, call.getUsageStatus());
    }

    @Test void actualUnknownUsageRemainsUnknownUntilTrustedReconciliation() {
        actualUsage();
        service.commitResult(new CommitResult(ref, lease(), 0, new AnswerUnknownUsage("answer")));
        assertEquals(UsageStatus.UNKNOWN, call.getUsageStatus());
        assertEquals(SettlementState.RESERVED, call.getSettlementState());
        assertEquals(0L, work.getConsumedTokens());
        service.reconcileUsage(new ReconcileUsage(ref,1,0,new Usage(120,30,true)));
        assertEquals(150L, work.getConsumedTokens());
        assertNull(call.getErrorReason());
        assertThrows(RuntimeException.class, () -> service.reconcileUsage(new ReconcileUsage(ref,1,0,new Usage(120,30,true))));
    }

    @Test void actualAmbiguousResultRemainsUnknownAndCannotBeClaimedAgain() {
        actualUsage();
        var result=service.commitResult(new CommitResult(ref,lease(),0,new Uncertain("RESPONSE_LOST")));
        assertEquals(ExecutionOutcome.UNKNOWN,result.outcome());
        assertEquals(UsageStatus.UNKNOWN,call.getUsageStatus());
        assertEquals(1L,work.getReservedModelCalls());
        assertTrue(service.claim(new Claim(ref.run().work(),work.getRevision(),"worker",Duration.ofSeconds(10))).isEmpty());
        verify(appender,never()).append(any());
    }

    @Test void zeroReservationRequiresExplicitActualModeInEveryCapability() {
        assertThrows(IllegalArgumentException.class, () -> new Reservation("r",0));
        assertThrows(IllegalArgumentException.class, () -> new AdmitCall(lease(),"model","input","digest",0,20));
        var reservation=new Reservation("r",0,TeamBudgetMode.ACTUAL_USAGE);
        assertThrows(IllegalArgumentException.class, () -> new Reservation("r",1,TeamBudgetMode.ACTUAL_USAGE));
        var scope=new NoResourceScope("scope",1,"digest",now,"s",new Initiator("1","127.0.0.1"));
        assertThrows(IllegalArgumentException.class, () -> new ModelPermit(ref,new Speaker("p","i"),scope,lease(),0,
                reservation,"model","input","digest",20,now.plusSeconds(30)));
        assertDoesNotThrow(() -> new ModelPermit(ref,new Speaker("p","i"),scope,lease(),0,
                reservation,"model","input","digest",20,now.plusSeconds(30),ModelPhase.SINGLE,null,null,0,TeamBudgetMode.ACTUAL_USAGE));
    }

    @Test void inputSnapshotCannotChangeFrozenWorkModeOrBypassStrictCounting() {
        var input=new AiTeamModelInput(); input.setMaxOutputTokens(20L);
        input.setBudgetMode(TeamBudgetMode.ACTUAL_USAGE); input.setInputCountStatus(InputCountStatus.UNKNOWN);
        assertFalse(DefaultTeamExecutionService.validInputBudget(work,input,0));
        work.setBudgetMode(TeamBudgetMode.ACTUAL_USAGE);
        assertTrue(DefaultTeamExecutionService.validInputBudget(work,input,0));
        input.setInputTokenCount(1L);
        assertFalse(DefaultTeamExecutionService.validInputBudget(work,input,0));
        work.setBudgetMode(TeamBudgetMode.STRICT); input.setBudgetMode(TeamBudgetMode.STRICT);
        input.setInputCountStatus(InputCountStatus.COUNTED);
        assertFalse(DefaultTeamExecutionService.validInputBudget(work,input,20));
        assertTrue(DefaultTeamExecutionService.validInputBudget(work,input,21));
    }

    @Test void callModeCannotChangeFrozenWorkModeDuringSettlement() {
        call.setBudgetMode(TeamBudgetMode.ACTUAL_USAGE);
        assertThrows(RuntimeException.class, () -> service.commitResult(new CommitResult(ref,lease(),0,
                new Answer("answer",new Usage(1,1,true)))));
        assertEquals(0L,work.getConsumedTokens());
        verifyNoInteractions(appender,events);
    }

    private void actualUsage() {
        work.setBudgetMode(TeamBudgetMode.ACTUAL_USAGE); call.setBudgetMode(TeamBudgetMode.ACTUAL_USAGE);
        work.setReservedTokens(0L); call.setReservedTokens(0L);
    }

    private Lease lease() { return new Lease(ref.run(), "worker", 1, 0, now.plusSeconds(30)); }
    private static LocalDateTime local(Instant t) { return LocalDateTime.ofInstant(t, ZoneOffset.UTC); }
}
