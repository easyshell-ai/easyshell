package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DraftReceiptMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.97", "migration, 1.2.126"})
    void preservesUnpinnedDraftsAndEnforcesOneReceiptPerDraftAndRun(String track, String prior) throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:receipts_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        String path = "classpath:db/" + track;
        try (var connection = source.getConnection()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            Flyway.configure().dataSource(source).locations(path).target(prior).load().migrate();
            db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(42,'owner','unused','USER',1)");
            db.update("""
                    INSERT INTO ai_chat_session(id,user_id,title,message_count)
                    VALUES('chat',42,'chat',2),('literal',42,'New chat',0)
                    """);
            db.update("""
                    INSERT INTO ai_chat_message(id,session_id,role,content)
                    VALUES(1,'chat','user','request'),(2,'chat','assistant','forms')
                    """);
            db.update("""
                    INSERT INTO ai_chat_business_draft(draft_id,actor_id,submission_digest,step_key,session_id,turn_id,
                        run_id,user_message_id,assistant_message_id,fields_json,targets_json,business_id,business_digest)
                    VALUES('a',42,REPEAT('a',64),'OPS_PLAN','chat','turn','producer',1,2,'{}','[]',10,REPEAT('b',64)),
                          ('b',42,REPEAT('b',64),'OPS_PLAN','chat','turn','producer',1,2,'{}','[]',11,REPEAT('c',64))
                    """);
            db.update("""
                    INSERT INTO ai_ops_plan_submission(actor_id,key_digest,request_digest,plan_id,submitted_version,
                        configuration_session_id) VALUES(42,REPEAT('a',64),REPEAT('b',64),10,3,'original')
                    """);
            assertThat(inventory(track, connection)).contains("MISSING_TABLE:ai_chat_draft_receipt",
                    "MISSING_TABLE:ai_chat_draft_event",
                    "MISSING_TABLE:ai_notification_delivery", "MISSING_TABLE:ai_notification_channel",
                    "MISSING_COLUMN:ai_chat_session.title_pending",
                    "MISSING_COLUMN:ai_ops_plan_submission.receipt_digest",
                    "MISSING_COLUMN:ai_chat_business_draft.cancelled_at",
                    "MISSING_COLUMN:ai_chat_business_draft.chat_provider", "MISSING_COLUMN:ai_chat_business_draft.chat_model");

            var upgrade = Flyway.configure().dataSource(source).locations(path).load();
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(5);
            upgrade.validate();
            assertThat(inventory(track, connection)).isEmpty();
            verifyExplicitTitleOptIn(db);
            verifyNotificationAdmission(db);
            assertThat(db.queryForList("SELECT * FROM ai_chat_draft_receipt")).isEmpty();
            assertThat(db.queryForList("SELECT * FROM ai_chat_draft_event")).isEmpty();
            assertThat(db.queryForList("""
                    SELECT configuration_session_id FROM ai_ops_plan_submission WHERE plan_id=10 AND submitted_version=3
                        AND receipt_digest IS NULL
                    """, String.class)).containsExactly("original");
            assertThat(db.queryForList("""
                    SELECT business_id FROM ai_chat_business_draft WHERE chat_provider IS NULL AND chat_model IS NULL
                        AND cancelled_at IS NULL
                    ORDER BY business_id
                    """, Long.class)).containsExactly(10L, 11L);

            String insert = """
                    INSERT INTO ai_chat_draft_receipt(draft_id,actor_id,session_id,turn_id,producer_run_id,
                        assistant_message_id,step_key,draft_version,business_id,business_digest,receipt_json)
                    SELECT draft_id,actor_id,session_id,turn_id,run_id,assistant_message_id,step_key,version,
                        business_id,business_digest,'{}' FROM ai_chat_business_draft
                    """;
            assertThat(db.update(insert)).isEqualTo(2);
            assertThat(db.queryForObject("""
                    SELECT COUNT(*) FROM ai_chat_draft_receipt WHERE state='PENDING' AND run_id IS NULL
                        AND created_at IS NOT NULL AND next_attempt_at IS NOT NULL AND watch_at IS NULL
                    """, Integer.class)).isEqualTo(2);
            assertThatThrownBy(() -> db.update(insert)).isInstanceOf(DuplicateKeyException.class);
            String bind = "UPDATE ai_chat_draft_receipt SET run_id='reply' WHERE draft_id=?";
            assertThat(db.update(bind, "a")).isOne();
            assertThatThrownBy(() -> db.update(bind, "b")).isInstanceOf(DuplicateKeyException.class);
            verifyCancellationReceipt(db);
            verifyOrderedEvents(db);
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            db.update("DELETE FROM ai_chat_business_draft WHERE draft_id='a'");
            assertThat(db.queryForList("SELECT draft_id FROM ai_chat_draft_receipt", String.class)).containsExactly("b");
            assertThat(db.queryForList("SELECT draft_id FROM ai_chat_draft_event", String.class)).containsExactly("b");

            db.execute("ALTER TABLE ai_notification_channel DROP CONSTRAINT fk_notification_channel_delivery");
            db.execute("ALTER TABLE ai_notification_channel DROP PRIMARY KEY");
            db.execute("ALTER TABLE ai_notification_channel ADD PRIMARY KEY(actor_id,channel_key,key_digest)");
            db.execute("ALTER TABLE ai_notification_delivery DROP PRIMARY KEY");
            db.execute("ALTER TABLE ai_notification_delivery ALTER COLUMN request_digest VARCHAR(64)");
            db.execute("ALTER TABLE ai_notification_channel ALTER COLUMN state SET DEFAULT 'SENT'");
            db.execute("ALTER TABLE ai_chat_draft_event DROP CONSTRAINT fk_draft_event_receipt");
            db.execute("ALTER TABLE ai_chat_draft_event DROP CONSTRAINT uk_draft_event_run");
            db.execute("ALTER TABLE ai_chat_draft_event DROP CONSTRAINT uk_draft_event_key");
            db.execute("ALTER TABLE ai_chat_draft_event DROP PRIMARY KEY");
            db.execute("DROP INDEX idx_draft_event_draft");
            db.execute("DROP INDEX idx_draft_event_due");
            db.execute("ALTER TABLE ai_chat_draft_receipt DROP CONSTRAINT uk_draft_receipt_run");
            db.execute("ALTER TABLE ai_chat_draft_receipt DROP CONSTRAINT fk_draft_receipt_draft");
            db.execute("ALTER TABLE ai_chat_draft_receipt DROP PRIMARY KEY");
            db.execute("DROP INDEX idx_draft_receipt_due");
            db.execute("DROP INDEX idx_draft_receipt_session");
            db.execute("DROP INDEX idx_draft_receipt_watch");
            db.execute("ALTER TABLE ai_chat_draft_receipt ALTER COLUMN watch_at SET DEFAULT CURRENT_TIMESTAMP(6)");
            db.execute("ALTER TABLE ai_chat_business_draft ALTER COLUMN chat_model VARCHAR(64)");
            db.execute("ALTER TABLE ai_chat_business_draft ALTER COLUMN cancelled_at DATETIME(3)");
            db.execute("ALTER TABLE ai_chat_draft_receipt ALTER COLUMN business_id SET NOT NULL");
            db.execute("ALTER TABLE ai_chat_draft_receipt ALTER COLUMN business_digest DROP NOT NULL");
            db.execute("ALTER TABLE ai_ops_plan_submission ALTER COLUMN receipt_digest VARCHAR(64)");
            db.execute("ALTER TABLE ai_chat_session ALTER COLUMN title_pending SET DEFAULT TRUE");
            assertThat(inventory(track, connection)).contains("MISSING_PRIMARY_KEY:ai_chat_draft_receipt.draft_id",
                    "INVALID_FOREIGN_KEY:ai_chat_draft_receipt.draft_id", "MISSING_UNIQUE_SLOT:ai_chat_draft_receipt.run_id",
                    "MISSING_INDEX:ai_chat_draft_receipt.idx_draft_receipt_due",
                    "MISSING_INDEX:ai_chat_draft_receipt.idx_draft_receipt_session",
                    "MISSING_INDEX:ai_chat_draft_receipt.idx_draft_receipt_watch",
                    "INVALID_COLUMN:ai_chat_draft_receipt.watch_at",
                    "INVALID_COLUMN:ai_chat_session.title_pending",
                    "MISSING_PRIMARY_KEY:ai_notification_delivery.actor_id,key_digest",
                    "MISSING_PRIMARY_KEY:ai_notification_channel.actor_id,key_digest,channel_key",
                    "INVALID_FOREIGN_KEY:ai_notification_channel.actor_id,key_digest",
                    "INVALID_COLUMN:ai_notification_delivery.request_digest", "INVALID_COLUMN:ai_notification_channel.state",
                    "INVALID_COLUMN:ai_chat_business_draft.cancelled_at", "INVALID_COLUMN:ai_chat_draft_receipt.business_id",
                    "INVALID_COLUMN:ai_chat_draft_receipt.business_digest",
                    "MISSING_PRIMARY_KEY:ai_chat_draft_event.id", "INVALID_FOREIGN_KEY:ai_chat_draft_event.draft_id",
                    "MISSING_UNIQUE_SLOT:ai_chat_draft_event.run_id", "MISSING_UNIQUE_SLOT:ai_chat_draft_event.draft_id,event_key",
                    "MISSING_INDEX:ai_chat_draft_event.idx_draft_event_draft", "MISSING_INDEX:ai_chat_draft_event.idx_draft_event_due",
                    "INVALID_COLUMN:ai_chat_business_draft.chat_model", "INVALID_COLUMN:ai_ops_plan_submission.receipt_digest");
        }
    }

    private static void verifyNotificationAdmission(JdbcTemplate db) {
        assertThat(db.queryForList("SELECT * FROM ai_notification_delivery")).isEmpty();
        assertThat(db.queryForList("SELECT * FROM ai_notification_channel")).isEmpty();
        String admit = """
                INSERT INTO ai_notification_delivery(actor_id,key_digest,request_digest,channels)
                VALUES(?,REPEAT('a',64),?,'first,second')
                """;
        String claim = """
                INSERT INTO ai_notification_channel(actor_id,key_digest,channel_key) VALUES(?,?,?)
                """;
        String key = "a".repeat(64);
        String request = "b".repeat(64);
        db.update(admit, 42, request);
        assertThatThrownBy(() -> db.update(admit, 42, "c".repeat(64))).isInstanceOf(DuplicateKeyException.class);
        assertThat(db.queryForObject("SELECT request_digest FROM ai_notification_delivery WHERE created_at IS NOT NULL",
                String.class)).isEqualTo(request);
        assertThatThrownBy(() -> db.update(claim, 43, key, "first")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update(claim, 42, "d".repeat(64), "first")).isInstanceOf(DataIntegrityViolationException.class);
        db.update(admit, 43, request);
        db.update(claim, 42, key, "first");
        db.update(claim, 42, key, "second");
        db.update(claim, 43, key, "first");
        assertThatThrownBy(() -> db.update(claim, 42, key, "first")).isInstanceOf(DuplicateKeyException.class);
        assertThat(db.queryForObject("""
                SELECT COUNT(*) FROM ai_notification_channel WHERE state='PENDING' AND receipt_json IS NULL
                """, Integer.class)).isEqualTo(3);
        assertThatThrownBy(() -> db.update("DELETE FROM ai_notification_delivery WHERE actor_id=42"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static void verifyExplicitTitleOptIn(JdbcTemplate db) {
        assertThat(db.queryForList("""
                SELECT title FROM ai_chat_session WHERE id IN ('chat','literal') AND title_pending=FALSE ORDER BY id
                """, String.class)).containsExactly("chat", "New chat");
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('implicit',42,'New chat',0)");
        db.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count,title_pending)
                VALUES('explicit',42,'New chat',0,TRUE)
                """);
        assertThat(db.queryForList("SELECT id FROM ai_chat_session WHERE title_pending=TRUE", String.class))
                .containsExactly("explicit");
    }

    private static void verifyCancellationReceipt(JdbcTemplate db) {
        db.update("""
                INSERT INTO ai_chat_business_draft(draft_id,actor_id,submission_digest,step_key,session_id,turn_id,
                    run_id,user_message_id,assistant_message_id,fields_json,targets_json,cancelled_at,step_ordinal)
                VALUES('c',42,REPEAT('c',64),'OPS_PLAN','chat','turn','producer',1,2,'{}','[]','2026-12-18 14:30:00.123456',1)
                """);
        String insert = """
                INSERT INTO ai_chat_draft_receipt(draft_id,actor_id,session_id,turn_id,producer_run_id,
                    assistant_message_id,step_key,draft_version,business_digest,receipt_json)
                SELECT draft_id,actor_id,session_id,turn_id,run_id,assistant_message_id,step_key,version,?,
                    '{"decision":"CANCELLED"}' FROM ai_chat_business_draft
                WHERE draft_id='c' AND cancelled_at='2026-12-18 14:30:00.123456'
                """;
        assertThatThrownBy(() -> db.update(insert, (Object) null)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.update(insert, "d".repeat(64))).isOne();
        assertThat(db.queryForList("""
                SELECT draft_id FROM ai_chat_draft_receipt WHERE business_id IS NULL AND watch_at IS NULL
                """, String.class)).containsExactly("c");
        db.update("DELETE FROM ai_chat_business_draft WHERE draft_id='c'");
    }

    private static void verifyOrderedEvents(JdbcTemplate db) {
        db.update("UPDATE ai_chat_draft_receipt SET watch_at='2026-12-18 14:30:00.123456' WHERE draft_id='a'");
        assertThat(db.queryForList("""
                SELECT draft_id FROM ai_chat_draft_receipt WHERE watch_at='2026-12-18 14:30:00.123456'
                """, String.class)).containsExactly("a");
        String insert = "INSERT INTO ai_chat_draft_event(draft_id,event_key,kind) VALUES(?,?,?)";
        String first = "1".repeat(64);
        String second = "2".repeat(64);
        assertThatThrownBy(() -> db.update(insert, "missing", first, "WAITING_QUESTION"))
                .isInstanceOf(DataIntegrityViolationException.class);
        db.update(insert, "a", first, "WAITING_QUESTION");
        db.update(insert, "b", first, "WAITING_APPROVAL");
        db.update(insert, "a", second, "COMPLETED");
        assertThatThrownBy(() -> db.update(insert, "a", first, "WAITING_APPROVAL")).isInstanceOf(DuplicateKeyException.class);
        assertThat(db.queryForList("""
                SELECT kind FROM ai_chat_draft_event WHERE draft_id='a' AND state='PENDING' AND run_id IS NULL
                    AND created_at IS NOT NULL AND next_attempt_at IS NOT NULL ORDER BY id
                """, String.class)).containsExactly("WAITING_QUESTION", "COMPLETED");
        String bind = "UPDATE ai_chat_draft_event SET run_id='event-reply' WHERE draft_id=? AND event_key=?";
        assertThat(db.update(bind, "a", first)).isOne();
        assertThatThrownBy(() -> db.update(bind, "b", first)).isInstanceOf(DuplicateKeyException.class);
    }

    private static List<String> inventory(String track, Connection connection) throws SQLException {
        return "finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(connection)
                : FinalSchemaContract.verifyBusinessActions(connection);
    }
}
