package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.team.execution.TeamExecutionService;
import com.easyshell.server.ai.team.model.ModelResult;
import com.easyshell.server.ai.team.model.TeamModelAdapter;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BoundedTeamWorkerTest {
    private final TeamExecutionService execution = mock(TeamExecutionService.class);
    private final TeamModelAdapter model = mock(TeamModelAdapter.class);
    private final TrustedRequestResolver resolver = mock(TrustedRequestResolver.class);
    private final TeamWorkerCandidates candidates = mock(TeamWorkerCandidates.class);
    private final TeamWorkerResultMapper mapper = mock(TeamWorkerResultMapper.class);
    private final Instant now = Instant.parse("2026-11-14T00:00:00Z");
    private final WorkRef work = new WorkRef("session", "topic", "work");
    private final RunRef run = new RunRef(work, "run");
    private final Lease lease = new Lease(run, "worker", 1, 1, now.plusSeconds(30));

    @Test void disabledNeverScansOrCallsDependencies() {
        var worker = worker(false);
        assertEquals(BoundedTeamWorker.TickResult.DISABLED, worker.executionTick());
        assertEquals(BoundedTeamWorker.TickResult.DISABLED, worker.maintenanceTick());
        assertFalse(worker.occupied());
        verifyNoInteractions(execution, model, resolver, candidates);
    }

    @Test void queryDoesNotGrantPermissionAndLostClaimNeverSends() {
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work, 0)));
        when(execution.claim(any())).thenReturn(Optional.empty());
        var worker = worker(true);
        assertEquals(BoundedTeamWorker.TickResult.CLAIM_LOST, worker.executionTick());
        assertFalse(worker.occupied());
        verifyNoInteractions(model, resolver);
        verify(execution, never()).admitCall(any());
    }

    @Test void rejectsAmbientTransactionBeforeQuerying() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class, () -> worker(true).executionTick());
        } finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
        verifyNoInteractions(execution, model, resolver, candidates);
    }

    @Test void rejectsOverLimitQueryWithoutClaiming() {
        var candidate = new TeamWorkerCandidates.Queued(work, 0);
        when(candidates.queued(1)).thenReturn(List.of(candidate, candidate));
        assertEquals(BoundedTeamWorker.TickResult.FAILED, worker(true).executionTick());
        verifyNoInteractions(execution, model, resolver);
    }

    @Test void expiryUsesServiceAuthorityAndContinuesAfterAStaleCandidate() {
        var second = new WorkRef("session", "topic", "other-work");
        when(candidates.expired(16)).thenReturn(List.of(
                new TeamWorkerCandidates.Expired(work, 2, StopReason.LEASE_EXPIRED),
                new TeamWorkerCandidates.Expired(second, 4, StopReason.DEADLINE_EXCEEDED)));
        when(execution.expireOrCancel(any())).thenThrow(new IllegalStateException("stale")).thenReturn(null);
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED, worker(true).maintenanceTick());
        verify(execution).expireOrCancel(new ExpireOrCancel(second, 4, StopReason.DEADLINE_EXCEEDED,
                new ExpiryScan("worker")));
        verifyNoInteractions(model, resolver);
        verify(candidates, never()).queued(anyInt());
    }

    @Test void expiryProjectionCannotImpersonateUserCancellation() {
        assertThrows(IllegalArgumentException.class,
                () -> new TeamWorkerCandidates.Expired(work, 0, StopReason.CANCEL_REQUESTED));
    }

    @Test void renewalUsesLatestLeaseAndSubmitsMapperResultWithoutReclassifyingUnknownUsage() {
        var permit = prepare();
        var mapped = new AnswerUnknownUsage("answer");
        when(mapper.map(eq(permit), any())).thenReturn(mapped);
        var renewed = new Lease(run, "worker", 1, 3, now.plusSeconds(50));
        var worker = worker(true);
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.CURRENT);
        when(execution.renew(any())).thenReturn(renewed);
        when(model.generate(any(), any())).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(BoundedTeamWorker.TickResult.PROCESSED, worker.maintenanceTick());
            return new ModelResult("answer", ModelResult.Status.SUCCESS, ModelResult.Usage.UNKNOWN);
        });
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED, worker.executionTick());
        verify(execution).commitResult(new CommitResult(permit.call(), renewed, permit.callRevision(), mapped));
        verify(mapper).map(eq(permit), argThat(result -> result.status() == ModelResult.Status.SUCCESS
                && !result.usage().known()));
        verify(model, times(1)).generate(any(), any());
        assertFalse(worker.occupied());
    }

    @Test void independentCancelRetainsSlotUntilOpaqueProviderActuallyExits() throws Exception {
        prepare();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var observedRun = new AtomicReference<OrchestrationRun>();
        var cancellation = new AtomicReference<Runnable>();
        var outcome = new AtomicReference<BoundedTeamWorker.TickResult>();
        var worker = new BoundedTeamWorker(new TeamWorkerOptions(true, "worker", Duration.ofSeconds(30), 16),
                execution, model, resolver, candidates, mapper, task -> cancellation.compareAndSet(null, task));
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.STOPPED);
        when(model.generate(any(), any())).thenAnswer(invocation -> {
            observedRun.set(invocation.getArgument(1));
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test release missing");
            return ModelResult.empty(ModelResult.Status.CANCELLED);
        });
        var thread = new Thread(() -> outcome.set(worker.executionTick()), "team-worker-test");
        thread.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(BoundedTeamWorker.TickResult.PROCESSED, worker.maintenanceTick());
            assertFalse(observedRun.get().isCancelled());
            verify(candidates).expired(16); // Cancellation has not run; expiry scan was not held up.
            assertNotNull(cancellation.get());
            cancellation.get().run(); // Explicitly act as the separate cancellation executor in this fake.
            assertTrue(observedRun.get().isCancelled());
            assertTrue(worker.occupied());
            assertEquals(BoundedTeamWorker.TickResult.BUSY, worker.executionTick());
            verify(execution, never()).commitResult(any());
        } finally {
            release.countDown();
            thread.join(5000);
        }
        assertFalse(thread.isAlive());
        assertFalse(worker.occupied());
        assertEquals(BoundedTeamWorker.TickResult.FAILED, outcome.get());
        verify(model, times(1)).generate(any(), any());
        verify(candidates, times(1)).queued(1);
    }

    @Test void stopBeforeFirstTickIsIdempotentAndDoesNotQuery() {
        var worker = worker(true);
        worker.requestStop();
        worker.requestStop();
        assertEquals(BoundedTeamWorker.TickResult.DISABLED, worker.executionTick());
        assertEquals(BoundedTeamWorker.TickResult.DISABLED, worker.maintenanceTick());
        assertFalse(worker.occupied());
        verifyNoInteractions(execution, model, resolver, candidates);
    }

    @Test void stopDuringModelRetainsSlotEvenWhenCancellationSubmissionIsRejected() {
        prepare();
        var worker = worker(true); // Default cancellation executor rejects instead of caller-runs.
        when(model.generate(any(), any())).thenAnswer(invocation -> {
            worker.requestStop();
            assertTrue(worker.occupied());
            assertFalse(((OrchestrationRun) invocation.getArgument(1)).isCancelled());
            assertEquals(BoundedTeamWorker.TickResult.DISABLED, worker.executionTick());
            assertEquals(BoundedTeamWorker.TickResult.DISABLED, worker.maintenanceTick());
            return ModelResult.empty(ModelResult.Status.CANCELLED);
        });
        assertEquals(BoundedTeamWorker.TickResult.FAILED, worker.executionTick());
        assertFalse(worker.occupied());
        verify(execution, never()).commitResult(any());
        verify(candidates, never()).expired(anyInt());
    }

    @Test void shutdownRetriesCurrentRunAfterOldCancellationHookReleasesExecutor() throws Exception {
        prepare();
        // Test lane has a hard capacity; busy CAS permits at most one outstanding callback.
        var lane = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(1));
        var oldHookEntered = new CountDownLatch(1);
        var releaseOldHook = new CountDownLatch(1);
        var oldHookExited = new CountDownLatch(1);
        var currentCancelled = new CountDownLatch(1);
        var busy = new java.util.concurrent.atomic.AtomicBoolean();
        CancellationExecutor cancellationExecutor = task -> {
            if (!busy.compareAndSet(false, true)) return false;
            lane.execute(() -> {
                try { task.run(); }
                finally { busy.set(false); oldHookExited.countDown(); }
            });
            return true;
        };
        var worker = new BoundedTeamWorker(new TeamWorkerOptions(true, "worker", Duration.ofSeconds(30), 16),
                execution, model, resolver, candidates, mapper, cancellationExecutor);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.STOPPED);
        when(model.generate(any(), any())).thenAnswer(invocation -> {
            OrchestrationRun current = invocation.getArgument(1);
            if (calls.incrementAndGet() == 1) {
                current.onCancel(() -> {
                    oldHookEntered.countDown();
                    try {
                        if (!releaseOldHook.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("release missing");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                });
                worker.maintenanceTick();
                assertTrue(oldHookEntered.await(5, TimeUnit.SECONDS));
                return ModelResult.empty(ModelResult.Status.CANCELLED);
            }
            current.onCancel(currentCancelled::countDown);
            worker.requestStop(); // Old hook still owns the sole cancellation lane.
            assertFalse(worker.tryCancelActive());
            assertFalse(current.isCancelled());
            assertTrue(worker.occupied());
            releaseOldHook.countDown();
            assertTrue(oldHookExited.await(5, TimeUnit.SECONDS));
            assertTrue(worker.tryCancelActive()); // Retry works even after stopping maintenance ticks.
            assertTrue(currentCancelled.await(5, TimeUnit.SECONDS));
            assertTrue(current.isCancelled());
            return ModelResult.empty(ModelResult.Status.CANCELLED);
        });
        try {
            assertEquals(BoundedTeamWorker.TickResult.FAILED, worker.executionTick());
            assertFalse(worker.occupied()); // Model exited despite its separate old hook still blocking.
            assertEquals(BoundedTeamWorker.TickResult.FAILED, worker.executionTick());
            assertEquals(2, calls.get());
            assertFalse(worker.occupied());
            assertTrue(worker.tryCancelActive());
        } finally {
            releaseOldHook.countDown();
            lane.shutdown();
            assertTrue(lane.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void realMapperBridgesFakeModelUnknownUsageToSuccessfulAnswerContract() {
        var permit = prepare();
        when(model.generate(any(), any())).thenReturn(
                new ModelResult("answer", ModelResult.Status.SUCCESS, ModelResult.Usage.UNKNOWN, true));
        var worker = new BoundedTeamWorker(new TeamWorkerOptions(true, "worker", Duration.ofSeconds(30), 16),
                execution, model, resolver, candidates, new DefaultTeamWorkerResultMapper());
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED, worker.executionTick());
        verify(execution).commitResult(new CommitResult(permit.call(), lease, permit.callRevision(),
                new AnswerUnknownUsage("answer")));
        verify(execution, times(1)).admitCall(any());
        verify(model, times(1)).generate(any(), any());
    }

    @Test void resolverCannotExceedAdmittedOutputCapAndNeverCallsModel() {
        var permit = prepare();
        when(resolver.resolve(permit)).thenReturn(new TeamModelAdapter.Request("provider", "model", "server role",
                List.of(), TeamModelAdapter.Limits.defaults(), 51));
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED, worker(true).executionTick());
        verifyNoInteractions(model, mapper);
        verify(execution).commitResult(new CommitResult(permit.call(), lease, permit.callRevision(),
                new Uncertain("MODEL_OUTCOME_UNRESOLVED")));
    }

    @Test void realMapperBridgesTrustedPreSendFailureWithoutFabricatedUsage() {
        var permit = prepare();
        when(model.generate(any(), any())).thenReturn(ModelResult.empty(ModelResult.Status.FAILED));
        var worker = new BoundedTeamWorker(new TeamWorkerOptions(true, "worker", Duration.ofSeconds(30), 16),
                execution, model, resolver, candidates, new DefaultTeamWorkerResultMapper());
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED, worker.executionTick());
        verify(execution).commitResult(new CommitResult(permit.call(), lease, permit.callRevision(),
                new NotSentFailure("MODEL_FAILED")));
        verify(model, times(1)).generate(any(), any());
    }

    private ModelPermit prepare() {
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work, 0)));
        when(candidates.expired(anyInt())).thenReturn(List.of());
        when(execution.claim(any())).thenReturn(Optional.of(lease));
        var scope = new NoResourceScope("snapshot", 1, "scope-digest", now, "session",
                new Initiator("user", "127.0.0.1"));
        var permit = new ModelPermit(new CallRef(run, "call"), new Speaker("seat", "identity"),
                scope, lease, 0, new Reservation("reservation", 100), "model", "input", "digest", 50,
                now.plusSeconds(20));
        when(resolver.prepare(any())).thenReturn(new TrustedRequestResolver.Prepared("model", "input", "digest", 100, 50));
        when(execution.admitCall(any())).thenReturn(permit);
        when(resolver.resolve(permit)).thenReturn(new TeamModelAdapter.Request("provider", "model", "server role",
                List.of(), TeamModelAdapter.Limits.defaults(), 50));
        return permit;
    }

    @Test void consultationPlanningRoutesClaimAdmissionRenewAndRawOutcomeWithoutSingleFallback() {
        var single = prepare();
        var consultation = mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        var experts = mock(TeamExpertCommitContext.class);
        var advancing = mock(TeamRootAdvanceCandidates.class);
        var expiry = mock(TeamConsultationExpiryCandidates.class);
        when(expiry.expired(16)).thenReturn(List.of());
        when(advancing.readyRoots(16)).thenReturn(List.of());
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work, 0, true)));
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        var permit = new ModelPermit(single.call(), single.speaker(), single.scope(), lease, 0, single.reservation(),
                single.modelConfigurationRef(), single.inputRef(), single.inputDigest(), 50, single.deadlineAt(),
                com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.PLANNING, null, null, 0);
        when(consultation.admitCall(any())).thenReturn(permit);
        when(resolver.resolve(permit)).thenReturn(new TeamModelAdapter.Request("provider", "model", "server role",
                List.of(), TeamModelAdapter.Limits.defaults(), 50));
        var renewed = new Lease(run, "worker", 1, 2, now.plusSeconds(40));
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.CURRENT);
        when(consultation.renew(any())).thenReturn(renewed);
        var worker = new BoundedTeamWorker(new TeamWorkerOptions(true, "worker", Duration.ofSeconds(30), 16),
                execution, model, resolver, candidates, new DefaultTeamWorkerResultMapper(), task -> false,
                consultation, experts, advancing, expiry);
        when(model.generate(any(), any())).thenAnswer(invocation -> {
            worker.maintenanceTick();
            return new ModelResult("invalid JSON", ModelResult.Status.SUCCESS, ModelResult.Usage.UNKNOWN, true);
        });
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED, worker.executionTick());
        verify(consultation).commitCoordinatorOutcome(new com.easyshell.server.ai.team.execution.TeamConsultationContract.CommitCoordinatorOutcome(
                permit.call(), renewed, 0, 2,
                new com.easyshell.server.ai.team.execution.TeamConsultationContract.StageSource(
                        com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.PLANNING, "input", null, null),
                new AnswerUnknownUsage("invalid JSON")));
        verify(execution, never()).claim(any());
        verify(execution, never()).admitCall(any());
        verify(execution, never()).renew(any());
        verify(execution, never()).commitResult(any());
        assertFalse(worker.occupied());
    }

    @Test void consultationUnknownPreparationFailureDoesNotTerminate() {
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        when(resolver.prepare(any())).thenThrow(new IllegalStateException("secret provider details"));
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),mock(TeamRootAdvanceCandidates.class),mock(TeamConsultationExpiryCandidates.class));
        assertEquals(BoundedTeamWorker.TickResult.FAILED,worker.executionTick());
        verify(consultation,never()).failUnadmitted(any(),any());
        verify(consultation,never()).admitCall(any());
        verifyNoInteractions(model);
    }

    @Test void consultationLeaseLostPreparationDoesNotTerminate() {
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        when(resolver.prepare(any())).thenThrow(new com.easyshell.server.ai.team.service.TeamFailure(409,"LEASE_LOST"));
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),mock(TeamRootAdvanceCandidates.class),mock(TeamConsultationExpiryCandidates.class));
        assertEquals(BoundedTeamWorker.TickResult.FAILED,worker.executionTick());
        verify(resolver,times(1)).prepare(lease);
        verify(consultation,never()).failUnadmitted(any(),any());
        verify(consultation,never()).admitCall(any());
        verifyNoInteractions(model);
    }

    @Test void consultationAdmissionExceptionDoesNotClaimNotSent() {
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        when(resolver.prepare(any())).thenReturn(new TrustedRequestResolver.Prepared("model","input","digest",100,50));
        when(consultation.admitCall(any())).thenThrow(new IllegalStateException("uncertain commit"));
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),mock(TeamRootAdvanceCandidates.class),mock(TeamConsultationExpiryCandidates.class));
        assertEquals(BoundedTeamWorker.TickResult.FAILED,worker.executionTick());
        verify(consultation,never()).failUnadmitted(any(),any());
        verifyNoInteractions(model);
    }

    @Test void renewedLeaseCannotBeUsedToTerminateOldPreparationFailure() {
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        var expiry=mock(TeamConsultationExpiryCandidates.class);
        var advancing=mock(TeamRootAdvanceCandidates.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.CURRENT);
        when(candidates.expired(anyInt())).thenReturn(List.of());
        when(expiry.expired(anyInt())).thenReturn(List.of());
        when(advancing.readyRoots(anyInt())).thenReturn(List.of());
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        var renewed=new Lease(run,"worker",1,2,now.plusSeconds(50));
        when(consultation.renew(any())).thenReturn(renewed);
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),advancing,expiry);
        when(resolver.prepare(lease)).thenAnswer(invocation -> {
            assertEquals(BoundedTeamWorker.TickResult.PROCESSED,worker.maintenanceTick());
            throw new IllegalStateException("prepare failed");
        });
        when(resolver.prepare(renewed)).thenThrow(new IllegalStateException("unknown"));
        assertEquals(BoundedTeamWorker.TickResult.FAILED,worker.executionTick());
        verify(resolver).prepare(renewed);
        verify(consultation,never()).failUnadmitted(any(),any());
        verify(consultation,never()).admitCall(any());
        verifyNoInteractions(model);
    }

    @Test void renewedPreparationBudgetFailureUsesNewEvidenceOnce() {
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        var expiry=mock(TeamConsultationExpiryCandidates.class);
        var advancing=mock(TeamRootAdvanceCandidates.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.CURRENT);
        when(candidates.expired(anyInt())).thenReturn(List.of());
        when(expiry.expired(anyInt())).thenReturn(List.of());
        when(advancing.readyRoots(anyInt())).thenReturn(List.of());
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        var renewed=new Lease(run,"worker",1,2,now.plusSeconds(50));
        when(consultation.renew(any())).thenReturn(renewed);
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),advancing,expiry);
        when(resolver.prepare(lease)).thenAnswer(invocation -> {
            worker.maintenanceTick();
            throw new com.easyshell.server.ai.team.service.TeamFailure(409,"LEASE_LOST");
        });
        when(resolver.prepare(renewed)).thenThrow(new com.easyshell.server.ai.team.service.TeamFailure(409,"BUDGET_EXHAUSTED"));
        assertEquals(BoundedTeamWorker.TickResult.FAILED,worker.executionTick());
        verify(resolver,times(2)).prepare(any());
        verify(consultation).failUnadmitted(renewed,com.easyshell.server.ai.team.execution.TeamConsultationService.PreparationFailure.BUDGET_EXHAUSTED);
        verify(consultation,never()).admitCall(any());
        verifyNoInteractions(model);
    }

    @Test void renewedPreparationSuccessUsesNewLeaseForAdmission() {
        var single=prepare();
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        var expiry=mock(TeamConsultationExpiryCandidates.class);
        var advancing=mock(TeamRootAdvanceCandidates.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.CURRENT);
        when(expiry.expired(anyInt())).thenReturn(List.of());
        when(advancing.readyRoots(anyInt())).thenReturn(List.of());
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        var renewed=new Lease(run,"worker",1,2,now.plusSeconds(50));
        when(consultation.renew(any())).thenReturn(renewed);
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),advancing,expiry);
        when(resolver.prepare(lease)).thenAnswer(invocation -> {
            worker.maintenanceTick();
            throw new com.easyshell.server.ai.team.service.TeamFailure(409,"LEASE_LOST");
        });
        when(resolver.prepare(renewed)).thenReturn(new TrustedRequestResolver.Prepared("model","input","digest",100,50));
        var permit=new ModelPermit(single.call(),single.speaker(),single.scope(),renewed,0,single.reservation(),
                "model","input","digest",50,single.deadlineAt(),
                com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.PLANNING,null,null,0);
        when(consultation.admitCall(any())).thenReturn(permit);
        when(resolver.resolve(permit)).thenThrow(new IllegalStateException("after admission"));
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED,worker.executionTick());
        verify(resolver,times(2)).prepare(any());
        verify(consultation).admitCall(argThat(admission -> admission.lease().equals(renewed)));
        verify(consultation,never()).failUnadmitted(any(),any());
        verifyNoInteractions(model);
    }

    @Test void firstSuccessfulPreparationDuringRenewalIsRechecked() {
        var single=prepare();
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        var expiry=mock(TeamConsultationExpiryCandidates.class);
        var advancing=mock(TeamRootAdvanceCandidates.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.CURRENT);
        when(expiry.expired(anyInt())).thenReturn(List.of());
        when(advancing.readyRoots(anyInt())).thenReturn(List.of());
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        var renewed=new Lease(run,"worker",1,2,now.plusSeconds(50));
        when(consultation.renew(any())).thenReturn(renewed);
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),advancing,expiry);
        var prepared=new TrustedRequestResolver.Prepared("model","input","digest",100,50);
        when(resolver.prepare(lease)).thenAnswer(invocation -> { worker.maintenanceTick(); return prepared; });
        when(resolver.prepare(renewed)).thenReturn(prepared);
        var permit=new ModelPermit(single.call(),single.speaker(),single.scope(),renewed,0,single.reservation(),
                "model","input","digest",50,single.deadlineAt(),
                com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.PLANNING,null,null,0);
        when(consultation.admitCall(any())).thenReturn(permit);
        when(resolver.resolve(permit)).thenThrow(new IllegalStateException("after admission"));
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED,worker.executionTick());
        verify(resolver,times(2)).prepare(any());
        verify(consultation).admitCall(argThat(admission -> admission.lease().equals(renewed)));
        verify(consultation,never()).failUnadmitted(any(),any());
        verifyNoInteractions(model);
    }

    @Test void maintenanceRenewsWhileRecheckBlocksAndSecondChangeAbandons() throws Exception {
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        var expiry=mock(TeamConsultationExpiryCandidates.class);
        var advancing=mock(TeamRootAdvanceCandidates.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.CURRENT);
        when(candidates.expired(anyInt())).thenReturn(List.of());
        when(expiry.expired(anyInt())).thenReturn(List.of());
        when(advancing.readyRoots(anyInt())).thenReturn(List.of());
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        var renewed=new Lease(run,"worker",1,2,now.plusSeconds(50));
        var twiceRenewed=new Lease(run,"worker",1,3,now.plusSeconds(60));
        when(consultation.renew(any())).thenReturn(renewed,twiceRenewed);
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),advancing,expiry);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        when(resolver.prepare(lease)).thenAnswer(invocation -> {
            worker.maintenanceTick();
            throw new com.easyshell.server.ai.team.service.TeamFailure(409,"LEASE_LOST");
        });
        when(resolver.prepare(renewed)).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
            throw new com.easyshell.server.ai.team.service.TeamFailure(409,"BUDGET_EXHAUSTED");
        });
        var executionThread=new Thread(worker::executionTick);
        var maintenanceResult=new AtomicReference<BoundedTeamWorker.TickResult>();
        var maintenanceThread=new Thread(() -> maintenanceResult.set(worker.maintenanceTick()));
        executionThread.start();
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            maintenanceThread.start();
            maintenanceThread.join(5000);
            assertFalse(maintenanceThread.isAlive(),"maintenance must not wait for preparation");
            assertEquals(BoundedTeamWorker.TickResult.PROCESSED,maintenanceResult.get());
        } finally {
            release.countDown();
            executionThread.join(5000);
            maintenanceThread.join(5000);
        }
        assertFalse(executionThread.isAlive());
        assertFalse(maintenanceThread.isAlive());
        verify(consultation,times(2)).renew(any());
        verify(consultation,never()).failUnadmitted(any(),any());
        verify(consultation,never()).admitCall(any());
        verify(resolver,times(2)).prepare(any());
        verifyNoInteractions(model);
    }

    @Test void consultationPreparationBudgetFailureUsesFixedBudgetCode() {
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work,0,true)));
        when(consultation.claim(any())).thenReturn(Optional.of(lease));
        when(resolver.prepare(any())).thenThrow(new com.easyshell.server.ai.team.service.TeamFailure(409,"BUDGET_EXHAUSTED"));
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),mock(TeamRootAdvanceCandidates.class),mock(TeamConsultationExpiryCandidates.class));
        assertEquals(BoundedTeamWorker.TickResult.FAILED,worker.executionTick());
        verify(consultation).failUnadmitted(lease,com.easyshell.server.ai.team.execution.TeamConsultationService.PreparationFailure.BUDGET_EXHAUSTED);
        verify(consultation,never()).admitCall(any());
        verifyNoInteractions(model);
    }

    @Test void consultationCandidateWithoutDependenciesFailsBeforeClaimOrModel() {
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work, 0, true)));
        assertEquals(BoundedTeamWorker.TickResult.FAILED, worker(true).executionTick());
        verifyNoInteractions(execution, model, resolver);
    }

    @Test void maintenanceSubmitsSystemExpirationBeforeAdvanceWithoutUserAuthority() {
        var consultation=mock(com.easyshell.server.ai.team.execution.TeamConsultationService.class);
        var expiry=mock(TeamConsultationExpiryCandidates.class);
        var advancing=mock(TeamRootAdvanceCandidates.class);
        var proof=new com.easyshell.server.ai.team.execution.TeamConsultationContract.SystemExpiration(work,4,2,
                com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpirationReason.DEADLINE_EXCEEDED,null);
        when(expiry.expired(16)).thenReturn(List.of(proof));
        when(advancing.readyRoots(16)).thenReturn(List.of());
        when(candidates.expired(16)).thenReturn(List.of());
        var worker=new BoundedTeamWorker(new TeamWorkerOptions(true,"worker",Duration.ofSeconds(30),16),
                execution,model,resolver,candidates,mapper,task->false,consultation,
                mock(TeamExpertCommitContext.class),advancing,expiry);
        assertEquals(BoundedTeamWorker.TickResult.PROCESSED,worker.maintenanceTick());
        var order=inOrder(consultation,advancing);
        order.verify(consultation).expireOrCancel(proof);
        order.verify(advancing).readyRoots(16);
        verify(consultation,never()).cancelTree(any());
        verifyNoInteractions(model,resolver);
    }

    private BoundedTeamWorker worker(boolean enabled) {
        return new BoundedTeamWorker(new TeamWorkerOptions(enabled, "worker", Duration.ofSeconds(30), 16),
                execution, model, resolver, candidates, mapper);
    }
}
