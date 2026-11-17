package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/** Real JDBC + migration tests; no memory store can satisfy restart assertions. */
class AiChatRunsPersistenceTest {
    private JdbcTemplate jdbc;
    private JdbcChatRunStore store;

    @BeforeEach void database() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:chat_runs_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1_2_21__chat_run_recovery.sql")).execute(ds);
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

    @Test void displayProjectionAndFailureSurviveRestartWithoutMetadataEnteringReplay() throws Exception {
        var runs = new AiChatRuns(store);
        var emitted = new CountDownLatch(1);
        var done = new CompletableFuture<Void>();
        var start = runs.start("session", Flux.concat(Flux.just(AgentEvent.error("safe failure")),
                Flux.range(0, 600).map(i -> AgentEvent.content("x")))
                .doOnComplete(emitted::countDown), done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(runs.snapshot(start.runId()).finalized()).isFalse();
        done.complete(null);
        var recovered = new AiChatRuns(store).snapshot(start.runId());
        assertThat(recovered.status()).isEqualTo("FAILED");
        assertThat(recovered.finalized()).isTrue();
        assertThat(recovered.error()).isEqualTo("safe failure");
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
        assertThat(store.find(failed.runId()).orElseThrow().finished()).isFalse();
        var eof = runs.events(failed.runId(), runs.snapshot(failed.runId()).latestSequence()).then().toFuture();
        assertThatThrownBy(() -> eof.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(runs.snapshot(failed.runId()).events().toString()).doesNotContain("raw-secret");
        failedDone.completeExceptionally(new RuntimeException("password=another-secret"));
        assertThatThrownBy(() -> eof.get(3, TimeUnit.SECONDS))
                .isInstanceOf(java.util.concurrent.ExecutionException.class)
                .hasCauseInstanceOf(com.easyshell.server.common.exception.BusinessException.class)
                .hasRootCauseMessage("AI chat failed");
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
