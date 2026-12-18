package com.easyshell.server.ai.context;

import com.easyshell.server.ai.context.AiMessageContextRepository.Entry;
import com.easyshell.server.ai.context.AiMessageContextRepository.State;
import com.easyshell.server.ai.context.ChatHistoryWindow.Row;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChatHistoryWindowTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
    private final ChatHistoryWindow window = new ChatHistoryWindow(db);

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void managedAppendCopiesOnlyTheRetainedPrefixAndRollsBackOnRevisionConflict() {
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content)
                SELECT x,'Root','user','original' FROM SYSTEM_RANGE(1,1001) AS numbers(x)
                """);
        db.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES (1002,'Fork','user','new')");
        var store = new AiMessageContextRepository(db);
        var original = new State("Fork", 0, null, "Root", 1001L, "THROUGH");
        var entries = java.util.stream.LongStream.rangeClosed(1, 1001).mapToObj(id -> new Entry("Root", id)).toList();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        tx.executeWithoutResult(status -> store.initialize(original, entries, 1, "FORK"));
        var retained = entries.subList(0, 501);
        var reverted = tx.execute(status -> store.advance(original, retained, 0L, 1, "REVERT"));
        tx.executeWithoutResult(status -> store.append(reverted, 1002, 1));
        var current = store.state("Fork").orElseThrow();
        assertThat(current.restoreRevision()).isNull();
        assertThat(current.revision()).isEqualTo(2);
        assertThat(store.entries("Fork", 0)).isEqualTo(entries);
        assertThat(store.entries("Fork", 1)).isEqualTo(retained);
        assertThat(store.entries("Fork", 2)).hasSize(502).startsWith(retained.toArray(Entry[]::new))
                .endsWith(new Entry("Fork", 1002));
        tx.executeWithoutResult(status -> store.append(current, 1002, 1));
        assertThat(store.state("Fork").orElseThrow()).isEqualTo(current);
        var stale = new State("Fork", 8, null, "Root", 1001L, "THROUGH");
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> store.append(stale, 1002, 1)));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_context_revision WHERE session_id='Fork'", Long.class)).isEqualTo(3);
        assertThat(store.entries("Fork", 9)).isEmpty();
    }

    @Test void localCursorBreaksTimestampTiesAndContinuesIntoUndatedMessages() {
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content,created_at) VALUES
                  (11,'Root','user','a','2026-01-01 10:00:00.123456'),
                  (12,'Root','assistant','b','2026-01-01 10:00:00.123456'),
                  (13,'Root','system','hidden','2026-01-01 10:00:01'),
                  (14,'Root','tool','c','2026-01-01 10:00:00.123455'),
                  (15,'Root','user','d',NULL),(16,'Root','background','e',NULL),
                  (17,'root','assistant','other','2026-01-01 10:00:02')
                """);
        assertThat(window.entries("Root", null, null, null, 2)).containsExactly(local(12), local(11));
        assertThat(window.entries("Root", null, null, 12L, 3)).containsExactly(local(11), local(14), local(16));
        assertThat(window.entries("Root", null, null, 14L, 5)).containsExactly(local(16), local(15));
        assertThat(window.entries("Root", null, null, 16L, 5)).containsExactly(local(15));
        assertThat(window.entries("Root", null, null, 15L, 5)).isEmpty();
        assertThat(window.containsAssistant("Root", null, 12)).isTrue();
        assertThat(window.containsAssistant("Root", null, 11)).isFalse();
        assertThat(window.containsAssistant("Root", null, 17)).isFalse();
        stale("Root", null, null, 13);
        stale("Root", null, null, 17);
        stale("Root", null, null, 999);
    }

    @Test void inheritedKeysKeepTheirSourceAndSnapshotOrdinalAcrossRevert() {
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES
                  (50,'Root','assistant','inherited'),(40,'Root','user','reverted'),
                  (30,'Fork','assistant','local'),(20,'Fork','system','hidden')
                """);
        var store = new AiMessageContextRepository(db);
        var original = new State("Fork", 0, null, "Root", 40L, "THROUGH");
        var inherited = new Entry("Root", 50);
        var question = new Entry("Root", 40);
        var answer = new Entry("Fork", 30);
        store.initialize(original, List.of(inherited, question, answer, new Entry("Fork", 20)), 1, "FORK");
        var reverted = store.advance(original, List.of(inherited), 0L, 1, "REVERT");
        var appended = store.advance(reverted, List.of(inherited, answer), null, 1, "APPEND");
        assertThat(store.appendBaseRevision(original)).isZero();
        assertThat(store.appendBaseRevision(reverted)).isEqualTo(1);
        assertThat(store.appendBaseRevision(appended)).isEqualTo(1);

        assertThat(window.entries("Fork", 0L, null, null, 2))
                .containsExactly(new Row(answer, 2L), new Row(question, 1L));
        assertThat(window.entries("Fork", 0L, null, 40L, 2)).containsExactly(new Row(inherited, 0L));
        assertThat(window.entries("Fork", 0L, 1L, null, 4))
                .containsExactly(new Row(answer, 2L), new Row(question, 1L));
        assertThat(window.entries("Fork", 0L, 1L, 30L, 2)).containsExactly(new Row(question, 1L));
        assertThat(window.entries("Fork", 1L, null, null, 2)).containsExactly(new Row(inherited, 0L));
        assertThat(window.containsAssistant("Fork", 1L, 50)).isTrue();
        assertThat(window.containsAssistant("Fork", 0L, 30)).isTrue();
        assertThat(window.containsAssistant("Fork", 1L, 30)).isFalse();
        assertThat(window.containsAssistant("fork", 0L, 30)).isFalse();
        stale("Fork", 0L, 1L, 50);
        stale("Fork", 0L, null, 20);
        stale("Fork", 1L, null, 30);
        stale("fork", 0L, null, 30);
    }

    @Test void aMessageIdAloneCannotEstablishSourceOrAssistantIdentity() {
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES
                  (1,'Root','assistant','a'),(2,'Root','Assistant','b')
                """);
        new AiMessageContextRepository(db).initialize(new State("Fork", 0, null, "Root", 1L, "THROUGH"),
                List.of(new Entry("root", 1)), 1, "FORK");
        assertThat(window.entries("Fork", 0L, null, null, 5)).isEmpty();
        assertThat(window.containsAssistant("Fork", 0L, 1)).isFalse();
        assertThat(window.containsAssistant("Root", null, 2)).isFalse();
        stale("Fork", 0L, null, 1);
    }

    @Test void deepPagesAndAssistantChecksReturnOnlyBoundedKeysAcrossTenThousandMessages() {
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content,created_at)
                SELECT x,'Root','assistant','fixture','2026-01-01 10:00:00' FROM SYSTEM_RANGE(1,10000) AS numbers(x)
                """);
        db.update("INSERT INTO ai_chat_context_revision(session_id,revision,operation,created_by) VALUES('Fork',0,'FORK',1)");
        db.update("""
                INSERT INTO ai_chat_context_entry(session_id,revision,ordinal,source_session_id,source_message_id)
                SELECT 'Fork',0,id-1,session_id,id FROM ai_chat_message WHERE session_id='Root'
                """);
        db.execute("SET QUERY_STATISTICS TRUE");
        assertThat(window.entries("Root", null, null, 101L, 3)).containsExactly(local(100), local(99), local(98));
        assertThat(window.entries("Fork", 0L, null, 101L, 3)).containsExactly(
                new Row(new Entry("Root", 100), 99L), new Row(new Entry("Root", 99), 98L), new Row(new Entry("Root", 98), 97L));
        assertThat(window.containsAssistant("Root", null, 1)).isTrue();
        assertThat(window.containsAssistant("Fork", 0L, 1)).isTrue();
        var reads = db.queryForList("""
                SELECT LOWER(sql_statement) AS sql_text,execution_count,cumulative_row_count
                  FROM information_schema.query_statistics
                 WHERE LOWER(sql_statement) LIKE '%from ai_chat_message%'
                    OR LOWER(sql_statement) LIKE '%from ai_chat_context_entry%'
                """);
        assertThat(reads).hasSize(6).allSatisfy(read -> {
            assertThat(((Number) read.get("execution_count")).intValue()).isOne();
            assertThat((String) read.get("sql_text")).doesNotContain("content", "process_data", "select *", "offset");
        });
        assertThat(reads).extracting(read -> ((Number) read.get("cumulative_row_count")).intValue())
                .containsExactlyInAnyOrder(1, 3, 1, 3, 1, 1);
        db.update("INSERT INTO ai_chat_context_revision(session_id,revision,operation,created_by) VALUES('Fork',1,'REVERT',1)");
        db.update("""
                INSERT INTO ai_chat_context_entry(session_id,revision,ordinal,source_session_id,source_message_id)
                SELECT 'Fork',1,id-1,session_id,id FROM ai_chat_message WHERE session_id='Root' AND id<=9998
                """);
        assertThat(window.entries("Fork", 0L, 1L, null, 50)).extracting(Row::ordinal).containsExactly(9999L, 9998L);
    }

    private static Row local(long id) { return new Row(new Entry("Root", id), null); }

    private void stale(String session, Long revision, Long exclude, long id) {
        var error = assertThrows(BusinessException.class, () -> window.entries(session, revision, exclude, id, 2));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isEqualTo("CHAT_CONTEXT_CHANGED");
    }
}
