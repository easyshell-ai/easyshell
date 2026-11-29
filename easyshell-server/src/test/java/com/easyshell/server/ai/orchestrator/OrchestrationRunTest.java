package com.easyshell.server.ai.orchestrator;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class OrchestrationRunTest {
    @Test
    void blockedProviderFactoryRetainsOwnershipAndCannotSubscribeAfterCancellation() throws Exception {
        OrchestrationRun run = new OrchestrationRun();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean subscribed = new AtomicBoolean();
        try {
            run.start(executor, () -> run.bind(() -> {
                entered.countDown();
                await(release);
                return Flux.defer(() -> { subscribed.set(true); return Flux.just("late"); });
            }).blockLast());
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            run.cancel();
            assertThat(run.quiescence()).isNotDone();
            release.countDown();
            run.quiescence().get(5, TimeUnit.SECONDS);
            assertThat(subscribed).isFalse();
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test
    void subscriptionCopiesDoNotShareMutablePlanState() {
        OrchestratorRequest original = new OrchestratorRequest();
        original.setExecutionPlan(ExecutionPlan.builder().steps(new java.util.ArrayList<>(java.util.List.of(
                ExecutionPlan.PlanStep.builder().index(0).hosts(new java.util.ArrayList<>(java.util.List.of("host")))
                        .inputVars(new java.util.HashMap<>(java.util.Map.of("a", "b"))).build()))).build());
        var first = original.subscriptionCopy();
        var second = original.subscriptionCopy();
        var step = first.getExecutionPlan().getSteps().get(0);
        step.setStatus("completed");
        step.getHosts().clear();
        step.getInputVars().clear();
        assertThat(second.getExecutionPlan().getSteps().get(0).getStatus()).isEqualTo("pending");
        assertThat(second.getExecutionPlan().getSteps().get(0).getHosts()).containsExactly("host");
        assertThat(original.getExecutionPlan().getSteps().get(0).getInputVars()).containsEntry("a", "b");
    }
    @Test
    void cancellationDisposesProviderAndPreservesAcceptedPartial() {
        OrchestrationRun run = new OrchestrationRun();
        AtomicBoolean disposed = new AtomicBoolean();
        var subscription = run.bind(() -> Flux.concat(Flux.just("partial"), Flux.<String>never())
                .doOnCancel(() -> disposed.set(true))).subscribe(run::append);
        run.cancel();
        assertThat(disposed).isTrue();
        assertThat(run.response()).isEqualTo("partial");
        run.append("late");
        assertThat(run.response()).isEqualTo("partial");
        subscription.dispose();
    }

    @Test
    void queuedCancellationAndLateRegistrationDoNotLeakOwnership() {
        OrchestrationRun run = new OrchestrationRun();
        AtomicReference<Runnable> queued = new AtomicReference<>();
        AtomicBoolean invoked = new AtomicBoolean();
        run.start(queued::set, () -> invoked.set(true));
        run.cancel();
        run.onCancel(() -> invoked.set(true));
        assertThat(run.quiescence()).isCompleted();
        invoked.set(false);
        queued.get().run();
        assertThat(invoked).isFalse();
    }

    @Test
    void activeOpaqueCallbackKeepsOwnershipUntilActualExit() throws Exception {
        OrchestrationRun run = new OrchestrationRun();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean second = new AtomicBoolean();
        try {
            run.start(executor, () -> {
                run.call(() -> { entered.countDown(); await(release); return null; });
                assertThatThrownBy(() -> run.call(() -> { second.set(true); return null; }))
                        .isInstanceOf(CancellationException.class);
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            run.cancel();
            assertThat(run.quiescence()).isNotDone();
            release.countDown();
            run.quiescence().get(5, TimeUnit.SECONDS);
            assertThat(second).isFalse();
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test
    void rejectedSchedulingAndCancelBeforeSubscribeFinishCleanly() {
        OrchestrationRun run = new OrchestrationRun();
        assertThatThrownBy(() -> run.start(task -> { throw new RejectedExecutionException(); }, () -> {}))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(run.quiescence()).isCompleted();
        run.cancel();
        assertThat(run.bind(() -> { throw new AssertionError("provider started"); })
                .collectList().block(Duration.ofSeconds(1))).isEmpty();
    }

    private static void await(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("latch timeout"); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
    }
}
