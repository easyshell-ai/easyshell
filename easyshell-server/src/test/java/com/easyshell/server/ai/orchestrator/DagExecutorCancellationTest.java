package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.config.AgenticConfigService;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.FluxSink;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DagExecutorCancellationTest {
    @Test
    void cancellationOfQueuedStepMarksItCancelledWithoutInvokingCallback() throws Exception {
        Fixture f = new Fixture();
        var queue = new LinkedBlockingQueue<Runnable>();
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue);
        org.springframework.test.util.ReflectionTestUtils.setField(f.dag, "dagExecutor", pool);
        CountDownLatch occupied = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService root = Executors.newSingleThreadExecutor();
        pool.execute(() -> {
            occupied.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        });
        try {
            assertThat(occupied.await(3, TimeUnit.SECONDS)).isTrue();
            f.run.start(root, () -> f.dag.executeDag(f.plan, f.request, f.sink, f.cancelled));
            Runnable queued = queue.poll(3, TimeUnit.SECONDS);
            assertThat(queued).isNotNull();
            assertThat(f.step.getStatus()).isEqualTo("running");
            f.run.cancel();
            f.run.quiescence().get(3, TimeUnit.SECONDS);
            assertThat(f.step.getStatus()).isEqualTo("cancelled");
            queued.run();
            verifyNoInteractions(f.engine);
        } finally { release.countDown(); root.shutdownNow(); pool.shutdownNow(); }
    }
    @Test
    void singleThreadPoolExecutesStepWithoutSubmittingItsChildToSamePool() throws Exception {
        Fixture f = new Fixture();
        when(f.engine.delegateSubAgent(any(), anyString(), anyString(), any(OrchestratorRequest.class))).thenReturn("result");
        ExecutorService root = Executors.newSingleThreadExecutor();
        try {
            f.run.start(root, () -> f.dag.executeDag(f.plan, f.request, f.sink, f.cancelled));
            f.run.quiescence().get(3, TimeUnit.SECONDS);
            assertThat(f.step.getStatus()).isEqualTo("completed");
            assertThat(f.step.getResult()).isEqualTo("result");
        } finally { root.shutdownNow(); f.shutdown(); }
    }

    @Test
    void timeoutCannotReleaseOpaqueToolOrAcceptLateResultOrGoto() throws Exception {
        Fixture f = new Fixture();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.step.setTimeoutSec(1);
        f.step.setOnFailure("goto:0");
        when(f.engine.delegateSubAgent(any(), anyString(), anyString(), any(OrchestratorRequest.class))).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timeout");
            return "late";
        });
        CompletableFuture<Void> cancellation = new CompletableFuture<>();
        f.run.onCancel(() -> cancellation.complete(null));
        ExecutorService root = Executors.newSingleThreadExecutor();
        try {
            f.run.start(root, () -> f.dag.executeDag(f.plan, f.request, f.sink, f.cancelled));
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            cancellation.get(3, TimeUnit.SECONDS);
            assertThat(f.run.quiescence()).isNotDone();
            release.countDown();
            f.run.quiescence().get(3, TimeUnit.SECONDS);
            assertThat(f.step.getResult()).isNull();
            assertThat(f.step.getStatus()).isEqualTo("timed_out");
            verify(f.engine, times(1)).delegateSubAgent(any(), anyString(), anyString(), any(OrchestratorRequest.class));
        } finally { release.countDown(); root.shutdownNow(); f.shutdown(); }
    }

    @Test
    void nullSubAgentResultIsStoredAsEmptyString() throws Exception {
        Fixture f = new Fixture();
        when(f.engine.delegateSubAgent(any(), anyString(), anyString(), any(OrchestratorRequest.class)))
                .thenReturn(null);
        ExecutorService root = Executors.newSingleThreadExecutor();
        try {
            f.run.start(root, () -> f.dag.executeDag(f.plan, f.request, f.sink, f.cancelled));
            f.run.quiescence().get(3, TimeUnit.SECONDS);
            assertThat(f.step.getStatus()).isEqualTo("completed");
            assertThat(f.step.getResult()).isEmpty();
        } finally { root.shutdownNow(); f.shutdown(); }
    }

    @Test
    void repeatedGotoToTheSameTargetAbortsAfterThreeLoops() throws Exception {
        Fixture f = new Fixture();
        f.step.setOnFailure("goto:0");
        when(f.engine.delegateSubAgent(any(), anyString(), anyString(), any(OrchestratorRequest.class)))
                .thenThrow(new IllegalStateException("boom"));
        ExecutorService root = Executors.newSingleThreadExecutor();
        try {
            f.run.start(root, () -> f.dag.executeDag(f.plan, f.request, f.sink, f.cancelled));
            f.run.quiescence().get(3, TimeUnit.SECONDS);
            assertThat(f.step.getStatus()).isEqualTo("aborted");
            verify(f.engine, times(4)).delegateSubAgent(any(), anyString(), anyString(),
                    any(OrchestratorRequest.class));
        } finally { root.shutdownNow(); f.shutdown(); }
    }

    @Test
    void shutdownClosesTheExecutor() {
        Fixture f = new Fixture();
        f.dag.shutdown();
        ExecutorService executor = (ExecutorService) org.springframework.test.util.ReflectionTestUtils
                .getField(f.dag, "dagExecutor");
        assertThat(executor.isShutdown()).isTrue();
    }

    private static class Fixture {
        final OrchestratorEngine engine = mock(OrchestratorEngine.class);
        final AgenticConfigService config = mock(AgenticConfigService.class);
        final OrchestrationRun run = new OrchestrationRun();
        final OrchestratorRequest request = new OrchestratorRequest();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final FluxSink<AgentEvent> sink = mock(FluxSink.class);
        final ExecutionPlan.PlanStep step = ExecutionPlan.PlanStep.builder().index(0).agent("execute")
                .description("test").timeoutSec(10).build();
        final ExecutionPlan plan = ExecutionPlan.builder().steps(List.of(step)).build();
        final DagExecutor dag;
        Fixture() {
            when(config.getInt(eq("ai.dag.max-concurrent-steps"), anyInt())).thenReturn(1);
            request.setRun(run);
            request.setUserId(1L);
            request.setSessionId("session");
            run.onCancel(() -> cancelled.set(true));
            dag = new DagExecutor(engine, mock(ConditionEvaluator.class), new PlanConfirmationManager(),
                    config, null);
            var settings = mock(com.easyshell.server.ai.agent.AgentDefinitionSettingsService.class);
            when(settings.resolve("operations")).thenReturn(com.easyshell.server.ai.agent.AgentDefinitionCatalog.defaults("operations"));
            dag.setAgentExecutionResolver(new com.easyshell.server.ai.agent.AgentExecutionResolver(settings));
        }
        void shutdown() {
            ((ExecutorService) org.springframework.test.util.ReflectionTestUtils.getField(dag, "dagExecutor")).shutdownNow();
        }
    }
}
