package db.support;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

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
