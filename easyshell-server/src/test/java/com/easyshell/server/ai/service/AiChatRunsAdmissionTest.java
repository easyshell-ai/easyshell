package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.*;

class AiChatRunsAdmissionTest {
    private final DriverManagerDataSource ds = new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(ds);
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(ds);
    private final ChatRunRepository repository = new ChatRunRepository(jdbc);
    private final JdbcChatRunStore store = new JdbcChatRunStore(repository, new ObjectMapper(), manager);
    private final ChatTurnService turns = new ChatTurnService(jdbc, manager, ignored -> {});
    private final CompletableFuture<Void> finalized = new CompletableFuture<>();
    private final CopyOnWriteArrayList<String> order = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Void> subscribed = new CompletableFuture<>();
    private final Flux<AgentEvent> source = Flux.<AgentEvent>empty().doOnSubscribe(ignored -> {
        order.add("subscribed");
        subscribed.complete(null);
    });

    private void register(String id) {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        assertThat(store.find(id).orElseThrow().snapshot().sessionId()).isEqualTo("A");
        turns.registerMessage("A", 1L, id, null, null);
        order.add("register");
    }

    private void registered(String id) {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(store.find(id)).isPresent();
        assertThat(turns.current("A").activeRunId()).isEqualTo(id);
        order.add("registered");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void registrationAndSnapshotRollBackTogetherBeforeAnyObserverOrSubscription(boolean rejectRegistration)
            throws Exception {
        var runs = new AiChatRuns(store);
        if (!rejectRegistration) {
            jdbc.execute("ALTER TABLE ai_chat_run_snapshot ADD CONSTRAINT reject_run CHECK (session_id <> 'A')");
        }
        assertThatThrownBy(() -> runs.startAdmitted("A", source, finalized, () -> null, id -> {
            register(id);
            if (rejectRegistration) throw new IllegalStateException("binding failed");
        }, null, this::registered)).isInstanceOf(RuntimeException.class);
        if (rejectRegistration) assertThat(order).containsExactly("register");
        else assertThat(order).isEmpty();
        assertThat(store.latest("A")).isEmpty();
        assertThat(turns.current("A")).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_attempt WHERE session_id='A'", Integer.class))
                .isZero();
        assertThat(runs.activeRunId("A")).isNull();
        if (!rejectRegistration) jdbc.execute("ALTER TABLE ai_chat_run_snapshot DROP CONSTRAINT reject_run");
        order.clear();
        var settings = new AiChatRuns.DeliverySettings("p", "m", null, "BUILD", null, true);
        var started = runs.startAdmitted("A", source, finalized, () -> null, this::register, settings, this::registered);
        subscribed.get(3, TimeUnit.SECONDS);
        assertThat(order).containsExactly("register", "registered", "subscribed");
        assertThat(runs.deliverySettings("A", started.runId())).isEqualTo(settings);
        finalized.complete(null);
    }

    @Test void lostCommitAndLostFenceRetryOnlyTheExactOrphanThenReconcileWithoutSubscription() {
        var fences = new AtomicInteger();
        var lost = new JdbcChatRunStore(repository, new ObjectMapper(), manager) {
            @Override public boolean admit(ChatRunRecord record, BooleanSupplier register) {
                super.admit(record, register);
                throw new IllegalStateException("lost commit acknowledgement");
            }

            @Override public void interruptAdmission(String continuationId, String id) {
                if (fences.incrementAndGet() == 1) throw new IllegalStateException("unavailable");
                super.interruptAdmission(continuationId, id);
            }
        };
        var runs = new AiChatRuns(lost);
        try {
            var other = runs.start("B", Flux.empty(), new CompletableFuture<>(), () -> null);
            assertThatThrownBy(() -> runs.startAdmitted("A", source, finalized, () -> null,
                    this::register, null, this::registered)).hasMessage("lost commit acknowledgement");
            String orphan = turns.current("A").activeRunId();
            assertThat(store.find(orphan).orElseThrow().finished()).isFalse();
            assertThat(runs.nonIdleSessions(List.of("A"))).containsExactly("A");
            runs.flushPending();
            runs.flushPending();
            assertThat(fences).hasValue(2);
            assertThat(store.find(other.runId()).orElseThrow().finished()).isFalse();
            assertThat(runs.snapshot(orphan).status()).isEqualTo("INTERRUPTED");
            turns.reconcile();
            assertThat(turns.current("A").lastError()).isEqualTo("INTERRUPTED");
            assertThat(order).containsExactly("register");
        } finally {
            runs.shutdownFlushWorkers();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void postCommitRegistrationOrSchedulingRejectionInterruptsOnlyTheBoundTurn(boolean rejectScheduling) {
        var scheduled = new AtomicReference<Runnable>();
        var runs = new AiChatRuns(store) {
            @Override void scheduleSubscription(Runnable task) {
                scheduled.set(task);
                finalized.complete(null); // Race the scheduler's rejection with caller cleanup.
                throw new RejectedExecutionException("scheduler unavailable");
            }
        };
        var events = new CopyOnWriteArrayList<ChatRunEndedEvent>();
        runs.setEventPublisher(event -> {
            var ended = (ChatRunEndedEvent) event;
            assertThat(store.find(ended.runId()).orElseThrow().finished()).isTrue();
            events.add(ended);
            turns.onRunEnded(ended);
        });
        assertThatThrownBy(() -> runs.startAdmitted("A", source, finalized, () -> null, this::register, null, id -> {
            registered(id);
            if (!rejectScheduling) throw new IllegalStateException("observer failed");
        })).hasMessage(rejectScheduling ? "scheduler unavailable" : "observer failed");
        finalized.completeExceptionally(new IllegalStateException("caller cleanup"));
        if (rejectScheduling) scheduled.get().run(); // Even a late scheduler callback cannot start it.
        var durable = store.latest("A").orElseThrow();
        String id = durable.snapshot().runId();
        assertThat(durable.finished()).isTrue();
        assertThat(durable.snapshot().status()).isEqualTo("INTERRUPTED");
        assertThat(runs.snapshot(id).status()).isEqualTo("INTERRUPTED");
        assertThat(turns.current("A").lastError()).isEqualTo("INTERRUPTED");
        assertThat(events).containsExactly(new ChatRunEndedEvent("A", id, "INTERRUPTED", false, false));
        assertThat(order).containsExactly("register", "registered");
    }

    private AiChatContinuationService dueMainAsk(String id) {
        var waits = new AiChatContinuationService(jdbc, new ObjectMapper(), manager);
        var deadline = StorageTime.now().minusMinutes(1);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('A',1,'chat',0)");
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,
                    state,request_version,requested_by,expires_at)
                VALUES('q','A',?,'ASK','Proceed?','{}','PENDING',1,1,?)
                """, id, deadline);
        waits.createWaiting("A", 1L, id, "MAIN", "QUESTION", "q", "call", "askUser",
                QuestionWaitFixture.ask("call"), "fp", deadline);
        assertThat(waits.expireDue()).isZero();
        return waits;
    }

    @ParameterizedTest
    @CsvSource({"true,FAILED", "false,FAILED", "true,CANCELLED", "false,CANCELLED"})
    void aRepairedWaitSupersedesBothLocalRecoveryPaths(boolean byIdFirst, String terminal) throws Exception {
        var runs = new AiChatRuns(store);
        var lifetime = new OrchestrationRun();
        lifetime.markWaitingInput();
        String id = runs.start("A", source, finalized, () -> lifetime).runId();
        subscribed.get(3, TimeUnit.SECONDS);
        runs.bindAssistantMessage(id, 12L);
        var waits = "CANCELLED".equals(terminal) ? dueMainAsk(id) : null;
        finalized.complete(null);
        assertThat(runs.snapshot(id).status()).isEqualTo("WAITING_INPUT");
        if (waits != null) assertThat(waits.expireDue()).isOne();
        else repairWait(id, terminal);
        assertThat((byIdFirst ? runs.snapshot(id) : runs.latest("A")).status()).isEqualTo(terminal);
        assertThat(runs.latest("A").status()).isEqualTo(terminal);
        assertThat(runs.snapshot(id).status()).isEqualTo(terminal);
        assertThat(runs.finalized("A", List.of(12L))).singleElement().satisfies(snapshot -> {
            assertThat(snapshot.status()).isEqualTo(terminal);
            assertThat(snapshot.finalized()).isTrue();
        });
    }

    @ParameterizedTest @ValueSource(strings = {"FAILED", "CANCELLED"})
    void repairBetweenCommitAndRetryCannotRepublishTheStaleWait(String terminal) {
        var lost = new JdbcChatRunStore(repository, new ObjectMapper(), manager) {
            @Override public void save(ChatRunRecord record) {
                super.save(record);
                if (record.finished()) throw new IllegalStateException("lost terminal acknowledgement");
            }
        };
        var runs = new AiChatRuns(lost);
        var events = new CopyOnWriteArrayList<Object>();
        runs.setEventPublisher(events::add);
        try {
            var lifetime = new OrchestrationRun();
            lifetime.markWaitingInput();
            String id = runs.start("A", source, finalized, () -> lifetime).runId();
            finalized.complete(null);
            assertThat(events).isEmpty();
            assertThat(runs.snapshot(id).finalized()).isFalse();
            repairWait(id, terminal);
            runs.flushPending();
            assertThat(events).containsExactly(new ChatRunEndedEvent("A", id, terminal, false, false));
            assertThat(runs.snapshot(id).finalized()).isTrue();
            assertThat(runs.snapshot(id).status()).isEqualTo(terminal);
        } finally {
            runs.shutdownFlushWorkers();
        }
    }

    private void repairWait(String id, String terminal) {
        assertThat(jdbc.update("UPDATE ai_chat_run_snapshot SET status=? "
                + "WHERE run_id=? AND finished=TRUE AND status='WAITING_INPUT'", terminal, id)).isEqualTo(1);
    }
}
