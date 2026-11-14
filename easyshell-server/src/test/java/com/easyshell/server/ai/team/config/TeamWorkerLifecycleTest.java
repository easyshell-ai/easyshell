package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.team.worker.*;
import com.easyshell.server.ai.team.execution.TeamExecutionService;
import com.easyshell.server.ai.team.model.*;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TeamWorkerLifecycleTest {
    @Test void realWorkerCloseRetriesNewActiveCancellationAfterOldHookFreesActualZeroQueueLane() throws Exception {
        var execution = mock(TeamExecutionService.class);
        var resolver = mock(TrustedRequestResolver.class);
        var candidates = mock(TeamWorkerCandidates.class);
        var lane = new TeamCancellationExecutor();
        var rejected = new CountDownLatch(1);
        var oldEntered = new CountDownLatch(1);
        var oldRelease = new CountDownLatch(1);
        var currentEntered = new CountDownLatch(1);
        var firstEntered = new CountDownLatch(1);
        var firstRelease = new CountDownLatch(1);
        var currentCancelled = new CountDownLatch(1);
        var currentRelease = new CountDownLatch(1);
        var work = new WorkRef("session", "topic", "work");
        var run = new RunRef(work, "run");
        var now = Instant.now();
        var lease = new Lease(run, "worker", 1, 1, now.plusSeconds(30));
        var scope = new NoResourceScope("snapshot", 1, "digest", now, "session", new Initiator("user", "source"));
        var permit = new ModelPermit(new CallRef(run, "call"), new Speaker("seat", "identity"), scope,
                lease, 0, new Reservation("reservation", 100), "config", "input", "digest", 50, now.plusSeconds(20));
        when(candidates.queued(1)).thenReturn(List.of(new TeamWorkerCandidates.Queued(work, 0)));
        when(candidates.expired(anyInt())).thenReturn(List.of());
        when(candidates.observe(any())).thenReturn(TeamWorkerCandidates.Observation.STOPPED);
        when(execution.claim(any())).thenReturn(Optional.of(lease));
        when(execution.admitCall(any())).thenReturn(permit);
        when(resolver.prepare(any())).thenReturn(new TrustedRequestResolver.Prepared("config", "input", "digest", 100, 50));
        when(resolver.resolve(any())).thenReturn(new TeamModelAdapter.Request("openai", "synthetic", "Coordinator",
                List.of(), TeamModelAdapter.Limits.defaults(), 50));
        var calls = new AtomicInteger();
        TeamModelAdapter model = (request, active) -> {
            if (calls.incrementAndGet() == 1) {
                active.onCancel(() -> { oldEntered.countDown(); await(oldRelease); });
                firstEntered.countDown();
                await(firstRelease);
            } else {
                active.onCancel(currentCancelled::countDown);
                currentEntered.countDown();
                await(currentRelease);
            }
            return ModelResult.empty(ModelResult.Status.CANCELLED);
        };
        var worker = new BoundedTeamWorker(new TeamWorkerOptions(true, "worker", Duration.ofSeconds(30), 16),
                execution, model, resolver, candidates, new DefaultTeamWorkerResultMapper(), callback -> {
                    boolean accepted = lane.tryExecute(callback);
                    if (!accepted) rejected.countDown();
                    return accepted;
                });
        var env = DeploymentTeamCatalogTest.environment("http://127.0.0.1:1");
        env.setProperty("easyshell.ai.team.execution.shutdown-wait-ms", "1500");
        var lifecycle = new TeamWorkerLifecycle(worker, TeamRuntimeSettings.read(env), lane);
        var first = new Thread(worker::executionTick, "config-first-model");
        var second = new Thread(worker::executionTick, "config-second-model");
        var closing = new Thread(lifecycle::stop, "config-close");
        try {
            lifecycle.start(); // Long tick intervals: the test drives the real worker explicitly.
            first.start();
            assertThat(firstEntered.await(2, TimeUnit.SECONDS)).isTrue();
            worker.maintenanceTick();
            assertThat(oldEntered.await(2, TimeUnit.SECONDS)).isTrue();
            firstRelease.countDown();
            first.join(2000);
            assertThat(first.isAlive()).isFalse();
            assertThat(worker.occupied()).isFalse();
            // The old cancellation still owns the actual lane after the first execution exits.
            second.start();
            assertThat(currentEntered.await(2, TimeUnit.SECONDS)).isTrue();
            long closeStarted = System.nanoTime();
            closing.start();
            assertThat(rejected.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(currentCancelled.getCount()).isEqualTo(1);
            oldRelease.countDown();
            assertThat(currentCancelled.await(2, TimeUnit.SECONDS)).isTrue();
            closing.join(2500);
            assertThat(closing.isAlive()).isFalse();
            assertThat(Duration.ofNanos(System.nanoTime() - closeStarted)).isLessThan(Duration.ofMillis(2500));
            assertThat(worker.occupied()).isTrue(); // Cancellation submission never releases an opaque call.
            assertThat(worker.executionTick()).isEqualTo(BoundedTeamWorker.TickResult.DISABLED);
            verify(execution, never()).commitResult(any());
        } finally {
            oldRelease.countDown(); firstRelease.countDown(); currentRelease.countDown();
            first.join(2000); second.join(2000); closing.join(2500);
            lifecycle.stop(); lane.shutdown(); lane.await(System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
        }
        assertThat(worker.occupied()).isFalse();
    }
    @Test void cancellationLaneRejectsWhileBusyWithoutQueueOrCallerRuns() throws Exception {
        var lane = new TeamCancellationExecutor();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        try {
            assertThat(lane.tryExecute(() -> {
                thread.set(Thread.currentThread()); entered.countDown(); await(release);
            })).isTrue();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(thread.get()).isNotSameAs(Thread.currentThread());
            assertThat(lane.tryExecute(() -> { throw new AssertionError("must not run"); })).isFalse();
            lane.shutdown();
            assertThat(lane.tryExecute(() -> { throw new AssertionError("must not run"); })).isFalse();
        } finally { release.countDown(); lane.shutdown(); lane.await(System.nanoTime() + Duration.ofSeconds(2).toNanos()); }
    }

    @Test void blockedExecutionDoesNotBlockMaintenanceAndStopIsBoundedAndStopsNewTicks() throws Exception {
        var worker = mock(BoundedTeamWorker.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var maintained = new CountDownLatch(2);
        when(worker.executionTick()).thenAnswer(invocation -> {
            entered.countDown(); await(release); return BoundedTeamWorker.TickResult.PROCESSED;
        });
        when(worker.maintenanceTick()).thenAnswer(invocation -> {
            maintained.countDown(); return BoundedTeamWorker.TickResult.PROCESSED;
        });
        var env = DeploymentTeamCatalogTest.environment("http://127.0.0.1:1");
        env.setProperty("easyshell.ai.team.execution.execution-interval-ms", "10");
        env.setProperty("easyshell.ai.team.execution.maintenance-interval-ms", "10");
        env.setProperty("easyshell.ai.team.execution.shutdown-wait-ms", "50");
        var cancellation = new TeamCancellationExecutor();
        var lifecycle = new TeamWorkerLifecycle(worker, TeamRuntimeSettings.read(env), cancellation);
        try {
            lifecycle.start();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(maintained.await(2, TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();
            lifecycle.stop();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
            assertThat(lifecycle.isRunning()).isFalse();
            verify(worker, times(1)).executionTick();
            verify(worker, times(1)).requestStop();
            lifecycle.stop();
            verify(worker, times(1)).requestStop();
            assertThat(cancellation.tryExecute(() -> { throw new AssertionError("closed"); })).isFalse();
        } finally { release.countDown(); lifecycle.stop(); }
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(10, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
