package com.easyshell.server.ai.service.stream;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import reactor.core.publisher.Flux;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

class ChatRunStoreTest {
    private final AtomicInteger connections = new AtomicInteger();
    private final DriverManagerDataSource ds = new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "") {
        @Override public Connection getConnection() throws SQLException {
            connections.incrementAndGet();
            return super.getConnection();
        }
    };
    private final JdbcTemplate jdbc = new JdbcTemplate(ds);
    private final ChatRunRepository repository = new ChatRunRepository(jdbc);
    private final DataSourceTransactionManager transactions = new DataSourceTransactionManager(ds);
    private final JdbcChatRunStore store = new JdbcChatRunStore(repository, new ObjectMapper(), transactions);

    @Test void latestReadsOneSessionInOneQueryWithUnfinishedFirstAndStableTies() {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,finished,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,created_at,assistant_message_id) VALUES
                ('first','s','RUNNING',FALSE,1,0,'',FALSE,'[]','2026-01-02',NULL),
                ('active','s','RUNNING',FALSE,1,0,'partial',FALSE,'[]','2026-01-02',NULL),
                ('older','s','RUNNING',FALSE,1,0,'',FALSE,'[]','2026-01-01',NULL),
                ('done','s','COMPLETED',TRUE,1,0,'',FALSE,'[]','2026-01-03',41),
                ('last','s','FAILED',TRUE,1,0,'final',FALSE,'[]','2026-01-03',42),
                ('late-insert','s','COMPLETED',TRUE,1,0,'',FALSE,'[]','2026-01-02',43),
                ('other','t','RUNNING',FALSE,1,0,'',FALSE,'[]','2026-01-04',NULL),
                ('other-done','t','COMPLETED',TRUE,1,0,'',FALSE,'[]','2026-01-05',42)
                """);
        connections.set(0);
        assertThat(repository.latest("s")).containsExactly(new ChatRunRepository.Row(
                "active", "s", "RUNNING", 1, 0, "partial", false, "[]", false, null));
        assertThat(connections).hasValue(1);
        jdbc.update("UPDATE ai_chat_run_snapshot SET finished=TRUE,status='INTERRUPTED' WHERE session_id='s' AND finished=FALSE");
        connections.set(0);
        assertThat(repository.latest("s")).containsExactly(new ChatRunRepository.Row(
                "last", "s", "FAILED", 1, 0, "final", false, "[]", true, 42L));
        assertThat(connections).hasValue(1);
        assertThat(repository.latest("missing")).isEmpty();
        assertThat(repository.finalized("s", List.of(42L, 41L)))
                .extracting(ChatRunRepository.Row::id).containsExactly("done", "last");
    }

    @Test void oneLightweightPageUsesActiveFirstThenTimestampThenRunOrder() {
        var runs = new AiChatRuns(store);
        var sessions = new ArrayList<>(IntStream.range(0, 94).mapToObj(n -> "ok-" + n).toList());
        var rows = new ArrayList<Object[]>();
        for (String id : sessions) rows.add(new Object[]{id, id, "COMPLETED", true});
        sessions.addAll(List.of("legacy", "retry", "failed", "active", "waiting", "interrupted"));
        rows.add(new Object[]{"retry-1", "retry", "FAILED", true});
        rows.add(new Object[]{"retry-2", "retry", "COMPLETED", true});
        rows.add(new Object[]{"fail-1", "failed", "COMPLETED", true});
        rows.add(new Object[]{"fail-2", "failed", "FAILED", true});
        rows.add(new Object[]{"active-1", "active", "RUNNING", false});
        rows.add(new Object[]{"active-2", "active", "COMPLETED", true});
        rows.add(new Object[]{"wait", "waiting", "WAITING_INPUT", true});
        rows.add(new Object[]{"interrupt", "interrupted", "INTERRUPTED", true});
        rows.add(new Object[]{"other", "unrequested", "FAILED", true});
        // Invalid event JSON would fail any full snapshot decode.
        jdbc.batchUpdate("""
                INSERT INTO ai_chat_run_snapshot (run_id,session_id,status,finished,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,created_at)
                VALUES (?,?,?,?,1,0,'',FALSE,'invalid','2026-01-01 12:00:00')
                """, rows);
        connections.set(0);
        assertThat(runs.nonIdleSessions(List.of())).isEmpty();
        assertThat(connections).hasValue(0);
        assertThat(runs.nonIdleSessions(sessions)).containsExactlyInAnyOrder("failed", "active", "waiting", "interrupted");
        assertThat(connections).hasValue(1);
        jdbc.update("UPDATE ai_chat_run_snapshot SET created_at='2026-01-02 12:00:00' WHERE run_id='retry-1'");
        assertThat(runs.nonIdleSessions(List.of("retry"))).containsExactly("retry");
    }

    @Test void lostInitialAcknowledgementFencesOnlyTheUnscheduledRunAndNeverResubscribes() {
        var subscriptions = new AtomicInteger();
        var lost = new JdbcChatRunStore(repository, new ObjectMapper(), transactions) {
            @Override public void save(ChatRunRecord record) {
                super.save(record);
                throw new IllegalStateException("lost acknowledgement");
            }
        };
        var runs = new AiChatRuns(lost);
        store.save(record("another", "B", "RUNNING", false));
        var source = Flux.<AgentEvent>empty().doOnSubscribe(s -> subscriptions.incrementAndGet());
        assertThatThrownBy(() -> runs.start("A", source, new CompletableFuture<>(), () -> null))
                .hasMessage("lost acknowledgement");
        assertThat(runs.activeRunId("A")).isNull();
        assertThat(store.latest("A").orElseThrow().snapshot().status()).isEqualTo("INTERRUPTED");
        assertThat(store.latest("B").orElseThrow().finished()).isFalse();
        assertThat(new AiChatRuns(store).latest("A").status()).isEqualTo("INTERRUPTED");
        assertThat(subscriptions).hasValue(0);
    }

    @Test void identicalTerminalRetryIsIdempotentButNoOtherWriteCanReplaceIt() {
        var terminal = record("id", "A", "COMPLETED", true);
        store.save(terminal);
        store.save(terminal);
        assertThatThrownBy(() -> store.save(record("id", "A", "FAILED", true))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.save(record("id", "A", "RUNNING", false))).isInstanceOf(IllegalStateException.class);
        assertThat(store.find("id")).contains(terminal);
    }

    @Test void delegatedCommitRequiresTheExactAttemptAndAnAssistantMessageInThatSession() {
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,parent_session_id,title,message_count) VALUES
                ('parent',7,NULL,'parent',0),('child',7,'parent','child',0)
                """);
        jdbc.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES
                (31,'parent','assistant','other'),(32,'child','user','task'),(33,'child','assistant','result')
                """);
        var start = record("run", "child", "RUNNING", false);
        var end = record("run", "child", "COMPLETED", true);
        store.save(start);
        var handoffs = new AtomicInteger();
        assertThatThrownBy(() -> store.saveDelegatedTerminal(end, () -> 33L, handoffs::incrementAndGet))
                .isInstanceOf(IllegalStateException.class);
        var turns = new com.easyshell.server.ai.service.ChatTurnService(jdbc, transactions, ignored -> {});
        turns.onRunStarted("child", 7L, "run", null, null, true);
        for (long invalid : List.of(31L, 32L, 34L)) {
            assertThatThrownBy(() -> store.saveDelegatedTerminal(end, () -> invalid, handoffs::incrementAndGet))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(store.find("run")).contains(start);
            assertThat(turns.attempts(turns.current("child").id())).singleElement().satisfies(
                    attempt -> assertThat(attempt.assistantMessageId()).isNull());
        }
        assertThat(handoffs).hasValue(0);
        assertThat(store.saveDelegatedTerminal(end, () -> 33L, handoffs::incrementAndGet)).isEqualTo(33L);
        assertThat(handoffs).hasValue(1);
        assertThat(store.find("run").orElseThrow().snapshot().assistantMessageId()).isEqualTo(33L);
    }

    private ChatRunRecord record(String id, String session, String status, boolean finished) {
        return new ChatRunRecord(new AiChatRuns.Snapshot(id, session, status, 1, 0, "",
                false, List.of(), "PERSISTENT"), finished);
    }
}
