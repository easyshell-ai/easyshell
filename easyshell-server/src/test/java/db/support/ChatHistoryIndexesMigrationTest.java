package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatHistoryIndexesMigrationTest {
    @TempDir Path directory;

    @ParameterizedTest
    @CsvSource({"migration, 1.2.127, 1.2.128", "finalmigration, 1.2.98, 1.2.99"})
    void completesPartialDdlAndPreservesHistoryAcrossColdRestart(String track, String prior, String target)
            throws SQLException {
        String path = "classpath:db/" + track;
        var source = new DriverManagerDataSource("jdbc:h2:file:" + directory.resolve("chat-history")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE", "sa", "");
        var db = new JdbcTemplate(source);
        try (var connection = source.getConnection()) {
            Flyway.configure().dataSource(source).locations(path).target(prior).load().migrate();
            var missing = new ArrayList<String>();
            ChatHistoryIndexesMigration.verify(connection, missing);
            assertThat(missing).containsExactlyInAnyOrder(
                    "MISSING_INDEX:ai_chat_message.idx_chat_message_history",
                    "MISSING_INDEX:ai_chat_run_snapshot.idx_chat_run_message",
                    "MISSING_INDEX:ai_chat_run_snapshot.idx_chat_run_latest");
            db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('s',7,'history',1)");
            db.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(41,'s','assistant','answer')");
            db.update("""
                    INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                        content,content_truncated,events_json,finished,assistant_message_id)
                    VALUES('r','s','COMPLETED',1,0,'answer',FALSE,'[]',TRUE,41)
                    """);
            db.execute("CREATE INDEX custom_history ON ai_chat_message(session_id,created_at,id)");
            db.execute("CREATE INDEX idx_chat_run_message ON ai_chat_run_snapshot(session_id,assistant_message_id,finished)");
            var history = db.queryForList("SELECT * FROM flyway_schema_history ORDER BY installed_rank");
            var upgrade = Flyway.configure().dataSource(source).locations(path).target(target).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(upgrade.info().current().getChecksum()).isNotNull();
            assertThat(db.queryForList("""
                    SELECT * FROM flyway_schema_history WHERE version IS NULL OR version<>? ORDER BY installed_rank
                    """, target)).isEqualTo(history);
        }
        try (var connection = source.getConnection()) {
            var restarted = Flyway.configure().dataSource(source).locations(path).target(target).load();
            restarted.validate();
            assertThat(restarted.migrate().migrationsExecuted).isZero();
            Flyway.configure().dataSource(source).locations(path).load().migrate();
            assertThat(inventory(track, connection)).isEmpty();
            assertThat(JdbcSchemaSupport.indexExists(connection, "ai_chat_message", "idx_chat_message_history")).isFalse();
            assertThat(FinalSchemaContract.hasIndex(connection, "ai_chat_run_snapshot", "idx_chat_run_latest",
                    false, List.of("session_id", "finished", "created_at", "run_order"))).isTrue();
            assertThat(db.queryForList("""
                    SELECT m.content FROM ai_chat_message m JOIN ai_chat_run_snapshot r
                    ON m.session_id=r.session_id AND m.id=r.assistant_message_id
                    WHERE r.run_id='r' AND r.finished=TRUE AND r.content=m.content
                    """, String.class)).containsExactly("answer");
            db.execute("DROP INDEX idx_chat_run_latest");
            db.execute("CREATE INDEX idx_chat_run_latest ON ai_chat_run_snapshot(session_id,created_at,finished,run_order)");
            assertThat(inventory(track, connection)).containsExactly("MISSING_INDEX:ai_chat_run_snapshot.idx_chat_run_latest");
        }
    }

    private static List<String> inventory(String track, Connection connection) throws SQLException {
        return "finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(connection)
                : FinalSchemaContract.verifyBusinessActions(connection);
    }
}
