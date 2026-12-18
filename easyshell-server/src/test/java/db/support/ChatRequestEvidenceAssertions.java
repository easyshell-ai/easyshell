package db.support;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Shared by the H2 upgrade and guarded MySQL rehearsals. */
public final class ChatRequestEvidenceAssertions {
    private static final String INSERT = """
            INSERT INTO ai_chat_request_evidence(invocation_id,session_id,actor_id,run_id,turn_id,
                attempt_no,iteration_no,retry_no,snapshot_json,snapshot_sha256)
            VALUES(?,?,42,'run','turn',?,?,?,?,?)
            """;
    private static final String DIGEST = "a".repeat(64);
    private static final String CALL = " WHERE invocation_id='proof-call'";

    private ChatRequestEvidenceAssertions() {}

    /** Destructive DDL rehearsal for a disposable migrated schema, outside any data transaction. */
    public static void verifyGuardReplay(Connection connection) throws SQLException {
        boolean h2 = "H2".equals(connection.getMetaData().getDatabaseProductName());
        String dropCheck = "ALTER TABLE ai_chat_request_evidence DROP " + (h2 ? "CONSTRAINT" : "CHECK")
                + " ck_chat_request_position";
        String addCheck = "ALTER TABLE ai_chat_request_evidence ADD CONSTRAINT ck_chat_request_position CHECK ";
        String dropUpdate = "DROP TRIGGER " + (h2 ? "trg_chat_request" : "trg_chat_request_update");
        try (var sql = connection.createStatement()) {
            ChatRequestEvidenceMigration.install(connection);
            sql.execute(dropUpdate);
            // Leave a missing guard alongside the wrong definition to prove preflight precedes repair.
            if (!h2) sql.execute("DROP TRIGGER trg_chat_request_insert");
            sql.execute(h2 ? """
                    CREATE TRIGGER trg_chat_request BEFORE INSERT, UPDATE, DELETE ON ai_chat_request_evidence
                    FOR EACH ROW AS 'org.h2.api.Trigger create() { return new org.h2.api.Trigger() {
                        public void fire(java.sql.Connection c, Object[] o, Object[] n) {}
                    }; }'
                    """ : """
                    CREATE TRIGGER trg_chat_request_update BEFORE UPDATE ON ai_chat_request_evidence FOR EACH ROW
                    BEGIN
                        IF FALSE THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CHAT_REQUEST_IMMUTABLE'; END IF;
                    END
                    """);
            assertConflict(connection, "INVALID_TRIGGER:ai_chat_request_evidence." + (h2 ? "trg_chat_request" : "update"));
            sql.execute(dropUpdate);
            sql.execute(dropCheck);
            sql.execute(addCheck + "(attempt_no > 0 AND iteration_no > 0 OR retry_no IN (0,1))");
            assertConflict(connection, "INVALID_CHECK:ai_chat_request_evidence.ck_chat_request_position");
            sql.execute(dropCheck);
            assertConflict(connection, "MISSING_CHECK:ai_chat_request_evidence.ck_chat_request_position");
            sql.execute(addCheck + "(attempt_no > 0 AND iteration_no > 0 AND retry_no IN (0,1))");
            ChatRequestEvidenceMigration.install(connection);
            ChatRequestEvidenceMigration.install(connection);
            assertThat(FinalSchemaContract.verifyBusinessActions(connection)).isEmpty();
        }
    }

    private static void assertConflict(Connection connection, String failure) throws SQLException {
        var before = FinalSchemaContract.verifyBusinessActions(connection);
        assertThat(before).contains(failure, "MISSING_TRIGGER:ai_chat_request_evidence.insert");
        assertThatThrownBy(() -> ChatRequestEvidenceMigration.install(connection))
                .isInstanceOf(SQLException.class).hasMessageContaining(failure);
        assertThat(FinalSchemaContract.verifyBusinessActions(connection)).containsExactlyInAnyOrderElementsOf(before);
    }

    public static void verify(JdbcTemplate db) {
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('proof-chat',42,'Evidence',1)");
        db.update("""
                INSERT INTO ai_chat_actual_usage(invocation_id,session_id,started_at,outcome) VALUES
                ('proof-call','proof-chat',CURRENT_TIMESTAMP,'RUNNING'),
                ('proof-retry','proof-chat',CURRENT_TIMESTAMP,'RUNNING')
                """);
        reject(db, "missing", "proof-chat", 1, 1, 0);
        reject(db, "proof-call", "missing", 1, 1, 0);
        reject(db, "proof-call", "proof-chat", 0, 1, 0);
        reject(db, "proof-call", "proof-chat", 1, 0, 0);
        reject(db, "proof-call", "proof-chat", 1, 1, -1);
        reject(db, "proof-call", "proof-chat", 1, 1, 2);
        immutable(db, """
                INSERT INTO ai_chat_request_evidence(invocation_id,session_id,actor_id,run_id,turn_id,
                    attempt_no,iteration_no,retry_no,snapshot_json,snapshot_sha256,response_received)
                VALUES('proof-call','proof-chat',42,'run','turn',1,1,0,'{}',?,TRUE)
                """, DIGEST);
        String snapshot = "{\"text\":\"" + "x".repeat(70_000) + "\"}";
        db.update(INSERT, "proof-call", "proof-chat", 1, 1, 0, snapshot, DIGEST);
        db.update(INSERT, "proof-retry", "proof-chat", 1, 1, 1, "{}", DIGEST);
        reject(db, "proof-call", "proof-chat", 2, 2, 1);
        assertThatThrownBy(() -> db.update("DELETE FROM ai_chat_actual_usage" + CALL))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.queryForObject("SELECT response_received FROM ai_chat_request_evidence" + CALL, Boolean.class)).isFalse();
        for (String change : List.of("run_id='RUN'", "actor_id=7", "iteration_no=2", "snapshot_json='{}'",
                "snapshot_sha256='" + "A".repeat(64) + "'")) {
            immutable(db, "UPDATE ai_chat_request_evidence SET response_received=TRUE," + change + CALL);
        }
        assertThat(db.update("UPDATE ai_chat_request_evidence SET response_received=TRUE" + CALL)).isOne();
        immutable(db, "UPDATE ai_chat_request_evidence SET response_received=FALSE" + CALL);
        immutable(db, "DELETE FROM ai_chat_request_evidence" + CALL);
        assertThat(db.queryForObject("SELECT snapshot_json FROM ai_chat_request_evidence" + CALL
                + " AND response_received=TRUE", String.class)).isEqualTo(snapshot);
        db.update("DELETE FROM ai_chat_session WHERE id='proof-chat'");
        assertThat(db.queryForList("SELECT invocation_id FROM ai_chat_request_evidence WHERE session_id='proof-chat'")).isEmpty();
        assertThat(db.queryForList("SELECT invocation_id FROM ai_chat_actual_usage WHERE session_id='proof-chat'", String.class))
                .containsExactlyInAnyOrder("proof-call", "proof-retry");
    }

    private static void reject(JdbcTemplate db, String call, String session, int attempt, int iteration, int retry) {
        assertThatThrownBy(() -> db.update(INSERT, call, session, attempt, iteration, retry, "{}", DIGEST))
                .hasCauseInstanceOf(SQLException.class);
    }

    private static void immutable(JdbcTemplate db, String sql, Object... args) {
        assertThatThrownBy(() -> db.update(sql, args)).cause().isInstanceOfSatisfying(SQLException.class,
                failure -> assertThat(failure.getSQLState()).isEqualTo("45000"));
    }
}
