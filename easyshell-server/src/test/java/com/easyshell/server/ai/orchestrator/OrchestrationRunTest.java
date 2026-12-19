package com.easyshell.server.ai.orchestrator;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class OrchestrationRunTest {
    @Test void cancellationBetweenTheReceiptAndResultDeliveryDoesNotLoseTheReceipt() {
        var run = new OrchestrationRun();
        var outcome = new ToolOutcome("app", "notebook", ToolOutcome.Status.SUCCEEDED, "SAVED");
        run.recordToolCall("app", "notebook", "{}");
        run.recordToolOutcome(outcome);
        run.cancel();
        assertThat(run.snapshotSegment().segments()).singleElement().satisfies(segment -> {
            assertThat(segment.getPartStatus()).isEqualTo("CANCELLED");
            assertThat(segment.getToolOutcome()).isEqualTo(outcome);
        });
    }

    @Test void onlyMatchingAdmittedReceiptsCanSettleAfterCancellationAndBeforeQuiescence() {
        var run = new OrchestrationRun("run");
        String id = run.newToolInvocationId();
        var receipt = new ToolOutcome(id, "delegateTask", ToolOutcome.Status.ACCEPTED, "CHILD_ADMITTED");
        run.recordToolCall(id, "delegateTask", "private");
        run.recordToolCall("later", "notebook", "private");
        run.recordToolResult(id, "notebook", "wrong", receipt);
        run.recordToolResult("later", "notebook", "wrong", receipt);
        run.cancel();
        run.recordToolResult(id, "delegateTask", "late text", receipt);
        run.recordToolResult(id, "delegateTask", "duplicate",
                new ToolOutcome(id, "delegateTask", ToolOutcome.Status.FAILED, "FAILED"));
        run.finishScheduling();
        run.recordToolResult("later", "notebook", "late", new ToolOutcome("later", "notebook", ToolOutcome.Status.SUCCEEDED, "SAVED"));
        var segments = run.snapshotSegment().segments();
        assertThat(segments).hasSize(2);
        assertThat(segments.get(0).getToolOutcome()).isEqualTo(receipt);
        assertThat(segments.get(0).getToolResult()).isNull();
        assertThat(segments.get(0).getPartStatus()).isEqualTo("CANCELLED");
        assertThat(segments.get(1).getToolOutcome()).isNull();
    }

    @Test void aSecondSubscriptionCannotScheduleAnotherExecutionOrCancelTheFirst() {
        var run = new OrchestrationRun("admitted");
        var queued = new LinkedBlockingQueue<Runnable>();
        var source = run.events(queued::add, sink -> sink.next(AgentEvent.content("once")));
        var first = source.collectList().toFuture();
        var duplicate = source.collectList().toFuture();
        assertThat(queued).hasSize(1);
        assertThat(duplicate).isCompletedExceptionally();
        assertThat(run.isCancelled()).isFalse();
        assertThat(first).isNotDone();
        queued.remove().run();
        assertThat(first.join()).extracting(AgentEvent::getContent).containsExactly("once");
    }

    @Test void unexpectedWorkerFailureReachesTheSubscriberOnlyAfterAdmittedWorkDrains() {
        var run = new OrchestrationRun("admitted");
        var queued = new LinkedBlockingQueue<Runnable>();
        var failure = new IllegalStateException("worker failed");
        var result = run.events(Runnable::run, sink -> {
            run.submit(queued::add, () -> run.append("accepted"));
            throw failure;
        }).collectList().toFuture();
        assertThat(result).isNotDone();
        assertThat(run.isFailed()).isTrue();
        queued.remove().run();
        assertThat(run.response()).isEqualTo("accepted");
        assertThatThrownBy(result::join).hasCause(failure);
    }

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
        var failedAtExit = run.quiescence().thenApply(ignored -> run.isFailed());
        assertThatThrownBy(() -> run.start(task -> { throw new RejectedExecutionException(); }, () -> {}))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(run.quiescence()).isCompleted();
        assertThat(failedAtExit).isCompletedWithValue(true);
        run.cancel();
        assertThat(run.bind(() -> { throw new AssertionError("provider started"); })
                .collectList().block(Duration.ofSeconds(1))).isEmpty();
    }

    private static void await(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("latch timeout"); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
    }
}
