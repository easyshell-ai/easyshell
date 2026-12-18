package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/** Restart the JDBC store against the complete schema, including recoverable waits. */
class AiChatRunsPersistenceTest {
    private JdbcTemplate jdbc;
    private JdbcChatRunStore store;

    @BeforeEach void database() {
        var ds = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(ds);
        store = new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper().findAndRegisterModules(),
                new DataSourceTransactionManager(ds));
    }

    @Test void restartReadsCommittedSnapshotAndEventsWithoutResubscribing() throws Exception {
        var runs = new AiChatRuns(store);
        var subscriptions = new AtomicInteger();
        var emitted = new CountDownLatch(1);
        var done = new CompletableFuture<Void>();
        var snapshot = runs.start("session", Flux.just(AgentEvent.content("hello"))
                .doOnSubscribe(s -> subscriptions.incrementAndGet()).doOnComplete(emitted::countDown), done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        // Content is deliberately not written once per token.
        assertThat(store.find(snapshot.runId()).orElseThrow().snapshot().latestSequence()).isZero();
        runs.bindAssistantMessage(snapshot.runId(), 123L);
        runs.flushPending();
        var restarted = new AiChatRuns(store);
        var recovered = restarted.snapshot(snapshot.runId());
        assertThat(recovered.status()).isEqualTo("INTERRUPTED");
        assertThat(recovered.content()).isEqualTo("hello");
        assertThat(recovered.assistantMessageId()).isEqualTo(123L);
        assertThat(recovered.latestSequence()).isEqualTo(1);
        assertThat(recovered.recoveryScope()).isEqualTo("PERSISTENT");
        assertThat(restarted.latest("session")).isEqualTo(recovered);
        assertThat(restarted.events(snapshot.runId(), 0).collectList().block(Duration.ofSeconds(3)))
                .extracting(AiChatRuns.Event::sequence).containsExactly(1L);
        restarted.stop(snapshot.runId());
        assertThat(subscriptions).hasValue(1);
    }

    @Test void completedFactsArePreservedAndContentBatchHasConsistentWatermarks() throws Exception {
        var runs = new AiChatRuns(store);
        var emitted = new CountDownLatch(1);
        var done = new CompletableFuture<Void>();
        var snapshot = runs.start("session", Flux.range(0, 600).map(i -> AgentEvent.content("x"))
                .doOnComplete(emitted::countDown), done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(store.find(snapshot.runId()).orElseThrow().snapshot().content()).isEmpty();
        done.complete(null);
        var restarted = new AiChatRuns(store);
        var recovered = restarted.snapshot(snapshot.runId());
        assertThat(recovered.status()).isEqualTo("COMPLETED");
        assertThat(recovered.finalized()).isTrue();
        assertThat(recovered.content()).hasSize(600);
        assertThat(recovered.latestSequence()).isEqualTo(600);
        assertThat(recovered.oldestSequence()).isEqualTo(89);
        assertThat(recovered.events()).hasSize(512);
        assertThatThrownBy(() -> restarted.events(snapshot.runId(), 0)).hasMessageContaining("gap");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void displayProjectionAndFailureSurviveRestartWithoutMetadataEnteringReplay(boolean legacy) throws Exception {
        var runs = new AiChatRuns(store);
        var emitted = new CountDownLatch(1);
        var done = new CompletableFuture<Void>();
        var failure = legacy ? AgentEvent.error("safe failure") : AgentEvent.failure(AgentEvent.Failure.MODEL_STREAM_TIMEOUT);
        var start = runs.start("session", Flux.concat(Flux.just(failure),
                Flux.range(0, 600).map(i -> AgentEvent.content("x")))
                .doOnComplete(emitted::countDown), done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(runs.snapshot(start.runId()).finalized()).isFalse();
        done.complete(null);
        var recovered = new AiChatRuns(store).snapshot(start.runId());
        assertThat(recovered.status()).isEqualTo("FAILED");
        assertThat(recovered.finalized()).isTrue();
        assertThat(recovered.error()).isEqualTo(legacy ? "safe failure" : null);
        assertThat(recovered.errorCode()).isEqualTo(legacy ? null : "MODEL_STREAM_TIMEOUT");
        assertThat(recovered.presentationEvents()).singleElement().satisfies(event ->
                assertThat(event.path("type").asText()).isEqualTo("ERROR"));
        assertThat(recovered.events()).hasSize(512).allSatisfy(event -> assertThat(event.sequence()).isPositive());
    }

    @Test void rejectedTransactionCannotExposeMixedContentAndWatermark() {
        var before = new AiChatRuns.Snapshot("run", "session", "RUNNING", 1, 0, "", false, java.util.List.of(), "PERSISTENT");
        store.save(new ChatRunRecord(before, false));
        jdbc.execute("ALTER TABLE ai_chat_run_snapshot ADD CONSTRAINT test_limit CHECK (latest_sequence < 2)");
        var bad = new AiChatRuns.Snapshot("run", "session", "RUNNING", 3, 2, "must rollback", false, java.util.List.of(), "PERSISTENT");
        assertThatThrownBy(() -> store.save(new ChatRunRecord(bad, false))).isInstanceOf(RuntimeException.class);
        assertThat(store.find("run").orElseThrow().snapshot()).isEqualTo(before);
    }

    @Test void lateStopAndProviderErrorsCannotTurnUncertainStorageIntoAChildReport() throws Exception {
        var runs = new AiChatRuns(store);
        var lifetime = new OrchestrationRun();
        var done = new CompletableFuture<Void>();
        var reports = new AtomicInteger();
        var settled = new CountDownLatch(1);
        var turns = new ChatTurnService(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), null);
        runs.setEventPublisher(event -> {
            if (event instanceof ChatRunEndedEvent end) turns.onRunEnded(end);
        });
        jdbc.execute("ALTER TABLE ai_chat_run_snapshot ADD CONSTRAINT reject_progress CHECK (finished OR latest_sequence=0)");
        var source = Flux.just(AgentEvent.toolResult("tool", "sent", "agent"), AgentEvent.error("late error"))
                .concatWith(Flux.error(new IllegalStateException("late provider failure")))
                .doFinally(signal -> settled.countDown());
        var run = runs.start("child", source, done, () -> lifetime, id -> {
            runs.ownFinalization(id, (snapshot, text) -> {
                reports.incrementAndGet();
                return null;
            });
            turns.onRunStarted("child", 9L, id, null, null, true);
        });
        assertThat(settled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(lifetime.isCancelled()).isTrue();
        assertThat(runs.acceptsSteer("child")).isFalse();
        jdbc.execute("ALTER TABLE ai_chat_run_snapshot DROP CONSTRAINT reject_progress");
        runs.stop(run.runId());
        done.completeExceptionally(new IllegalStateException("late finalizer failure"));
        var persisted = store.find(run.runId()).orElseThrow();
        assertThat(persisted.finished()).isTrue();
        assertThat(persisted.snapshot().status()).isEqualTo("UNKNOWN");
        assertThat(runs.snapshot(run.runId()).status()).isEqualTo("UNKNOWN");
        var terminal = turns.current("child");
        assertThat(terminal.status()).isEqualTo("UNKNOWN");
        assertThat(terminal.activeRunId()).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_attempt WHERE run_id=?",
                String.class, run.runId())).isEqualTo("UNKNOWN");
        assertThat(reports).hasValue(0);
    }

    @Test void activeRunWinsOverLaterFailedAttemptAndErrorWaitsForQuiescence() throws Exception {
        var runs = new AiChatRuns(store);
        var activeDone = new CompletableFuture<Void>();
        var active = runs.start("session", Flux.never(), activeDone, () -> new OrchestrationRun());
        var failedDone = new CompletableFuture<Void>();
        var observed = new CountDownLatch(1);
        var failed = runs.start("session", Flux.<AgentEvent>error(new RuntimeException("password=raw-secret"))
                .doFinally(signal -> observed.countDown()), failedDone, () -> null);
        assertThat(observed.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(runs.snapshot(failed.runId()).status()).isEqualTo("FAILED");
        assertThat(runs.snapshot(failed.runId()).errorCode()).isEqualTo("CHAT_RUN_FAILED");
        assertThat(runs.snapshot(failed.runId()).error()).isNull();
        assertThat(store.find(failed.runId()).orElseThrow().finished()).isFalse();
        var eof = runs.events(failed.runId(), runs.snapshot(failed.runId()).latestSequence()).then().toFuture();
        assertThatThrownBy(() -> eof.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(runs.snapshot(failed.runId()).events().toString()).doesNotContain("raw-secret");
        failedDone.completeExceptionally(new RuntimeException("password=another-secret"));
        assertThatThrownBy(() -> eof.get(3, TimeUnit.SECONDS))
                .isInstanceOf(java.util.concurrent.ExecutionException.class)
                .hasCauseInstanceOf(com.easyshell.server.common.exception.BusinessException.class)
                .hasRootCauseMessage("CHAT_RUN_FAILED");
        assertThat(runs.latest("session").runId()).isEqualTo(active.runId());
        assertThat(store.find(failed.runId()).orElseThrow().finished()).isTrue();
        activeDone.complete(null);
    }

    @Test void errorAndToolResultAreFilteredBeforeCachingAndStorage() throws Exception {
        var runs = new AiChatRuns(store);
        var emitted = new CountDownLatch(1);
        var done = new CompletableFuture<Void>();
        var snapshot = runs.start("session", Flux.just(AgentEvent.error("password=bad-secret"),
                        AgentEvent.toolResult("tool", "{\"api_key\":\"tool-secret\"}", "agent"))
                .doOnComplete(emitted::countDown), done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(runs.snapshot(snapshot.runId()).events().toString()).doesNotContain("bad-secret", "tool-secret");
        assertThat(jdbc.queryForObject("SELECT events_json FROM ai_chat_run_snapshot WHERE run_id=?", String.class, snapshot.runId()))
                .doesNotContain("bad-secret", "tool-secret").contains("***");
        done.complete(null);
    }
}
