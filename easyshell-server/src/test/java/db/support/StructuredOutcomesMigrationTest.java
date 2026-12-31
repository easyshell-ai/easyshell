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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StructuredOutcomesMigrationTest {
    private static final String OPS_EVENT = "{\"eventCode\":\"OPS_TEST\",\"eventParams\":{\"count\":3}}";
    private static final String CHAT_EVENT = "{\"eventCode\":\"CHAT_TEST\",\"eventParams\":{}}";
    @TempDir Path directory;

    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.102, 1.2.103, false", "migration, 1.2.131, 1.2.132, false",
                "finalmigration, 1.2.102, 1.2.103, true", "migration, 1.2.131, 1.2.132, true"})
    void preservesUnknownsAndCommittedOutcomesAcrossRestart(String track, String prior, String target, boolean partial)
            throws SQLException {
        String path = "classpath:db/" + track;
        var source = new DriverManagerDataSource("jdbc:h2:file:" + directory.resolve("outcomes")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE", "sa", "");
        var db = new JdbcTemplate(source);
        try (var connection = source.getConnection()) {
            var before = Flyway.configure().dataSource(source).locations(path).target(prior).load();
            before.migrate();
            assertThat(before.info().current().getVersion().getVersion()).isEqualTo(prior);
            assertThat(inventory(track, connection)).containsExactlyInAnyOrder(
                    "MISSING_COLUMN:workflow_node_run.error_code", "MISSING_COLUMN:host_security_notification.delivery_receipt_json",
                    "MISSING_COLUMN:ai_chat_attachment.parse_status", "MISSING_COLUMN:ai_chat_attachment.text_pages",
                    "MISSING_COLUMN:ai_chat_attachment.total_pages", "MISSING_COLUMN:ai_ops_notice.event_json",
                    "MISSING_COLUMN:ai_chat_notification.event_json");
            db.update("""
                    INSERT INTO workflow_node_run(id,run_id,node_key,node_type,status,error_message)
                    VALUES('node','run','key','APPROVAL','FAILED','APPROVAL_TIMEOUT')
                    """);
            db.update("""
                    INSERT INTO host_security_notification(event_id,severity,event_type,channel,dedupe_key,status,last_error)
                    VALUES('event','HIGH','FINDING_NEW','mail','key','FAILED','{"delivered":1}')
                    """);
            db.update("""
                    INSERT INTO ai_chat_attachment(id,original_name,media_type,size_bytes,uploader_user_id,extracted_text,created_at)
                    VALUES('pdf','file.pdf','application/pdf',123,42,'PARTIAL 2/7',CURRENT_TIMESTAMP)
                    """);
            db.update("""
                    INSERT INTO ai_ops_notice(incident_id,user_id,notice_type,event_key,channel,title,body,state,created_at)
                    VALUES(7,42,'ALERT','legacy','mail','CHAT_TEST',?,'PENDING',CURRENT_TIMESTAMP)
                    """, CHAT_EVENT);
            db.update("""
                    INSERT INTO ai_chat_notification(id,user_id,kind,title,body,dedupe_key)
                    VALUES('chat',42,'ALERT','OPS_TEST',?,'legacy')
                    """, OPS_EVENT);
            if (partial) {
                db.execute("ALTER TABLE workflow_node_run ADD COLUMN error_code VARCHAR(128) NULL");
                db.execute("ALTER TABLE host_security_notification ADD COLUMN delivery_receipt_json TEXT NULL");
                db.execute("ALTER TABLE ai_chat_attachment ADD COLUMN parse_status VARCHAR(32) NULL");
                db.update("UPDATE ai_chat_attachment SET parse_status='RECORDED' WHERE id='pdf'");
                db.execute("ALTER TABLE ai_ops_notice ADD COLUMN event_json TEXT NULL");
                db.update("UPDATE ai_ops_notice SET event_json=? WHERE event_key='legacy'", OPS_EVENT);
                assertThat(inventory(track, connection)).containsExactlyInAnyOrder(
                        "MISSING_COLUMN:ai_chat_attachment.text_pages", "MISSING_COLUMN:ai_chat_attachment.total_pages",
                        "MISSING_COLUMN:ai_chat_notification.event_json");
            }
        }
        try (var connection = source.getConnection()) {
            var upgrade = Flyway.configure().dataSource(source).locations(path).target(target).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(upgrade.info().current().getVersion().getVersion()).isEqualTo(target);
            assertThat(upgrade.info().current().getChecksum()).isEqualTo(-995394576);
            upgrade.validate();
            assertThat(inventory(track, connection)).isEmpty();
            assertThat(db.queryForList("""
                    SELECT error_message FROM workflow_node_run WHERE id='node' AND error_code IS NULL
                    """, String.class)).containsExactly("APPROVAL_TIMEOUT");
            assertThat(db.queryForList("""
                    SELECT last_error FROM host_security_notification WHERE event_id='event' AND delivery_receipt_json IS NULL
                    """, String.class)).containsExactly("{\"delivered\":1}");
            assertThat(db.queryForMap("""
                    SELECT extracted_text,parse_status FROM ai_chat_attachment WHERE id='pdf' AND text_pages IS NULL
                        AND total_pages IS NULL AND original_name='file.pdf' AND size_bytes=123 AND uploader_user_id=42
                    """)).containsEntry("extracted_text", "PARTIAL 2/7").containsEntry("parse_status", partial ? "RECORDED" : null);
            verifyEvents(db, partial ? OPS_EVENT : null, null);
            if (!partial) db.update("UPDATE ai_ops_notice SET event_json=? WHERE event_key='legacy'", OPS_EVENT);
            db.update("UPDATE ai_chat_notification SET event_json=? WHERE id='chat'", CHAT_EVENT);
            db.update("UPDATE workflow_node_run SET error_code=? WHERE id='node'", "X".repeat(128));
            db.update("UPDATE host_security_notification SET delivery_receipt_json=? WHERE event_id='event'", "{\"delivered\":0}");
            db.update("UPDATE ai_chat_attachment SET parse_status='PARTIAL',text_pages=3,total_pages=12 WHERE id='pdf'");
        }
        try (var connection = source.getConnection()) {
            var restart = Flyway.configure().dataSource(source).locations(path).target(target).load();
            restart.validate();
            assertThat(restart.migrate().migrationsExecuted).isZero();
            StructuredOutcomesMigration.install(connection);
            assertThat(inventory(track, connection)).isEmpty();
            assertThat(db.queryForObject("SELECT error_code FROM workflow_node_run WHERE id='node'", String.class))
                    .isEqualTo("X".repeat(128));
            assertThat(db.queryForObject("""
                    SELECT delivery_receipt_json FROM host_security_notification WHERE event_id='event'
                    """, String.class)).isEqualTo("{\"delivered\":0}");
            assertThat(db.queryForMap("SELECT parse_status,text_pages,total_pages FROM ai_chat_attachment WHERE id='pdf'"))
                    .containsEntry("parse_status", "PARTIAL").containsEntry("text_pages", 3).containsEntry("total_pages", 12);
            verifyEvents(db, OPS_EVENT, CHAT_EVENT);
            verifyConflicts(track, connection, db);
        }
    }

    private static void verifyEvents(JdbcTemplate db, String opsPayload, String chatPayload) {
        assertThat(db.queryForMap("""
                SELECT title,body,event_json FROM ai_ops_notice WHERE event_key='legacy' AND incident_id=7
                    AND user_id=42 AND channel='mail' AND state='PENDING'
                """)).containsEntry("title", "CHAT_TEST").containsEntry("body", CHAT_EVENT).containsEntry("event_json", opsPayload);
        assertThat(db.queryForMap("""
                SELECT title,body,event_json FROM ai_chat_notification WHERE id='chat' AND dedupe_key='legacy'
                    AND user_id=42 AND state='UNREAD'
                """)).containsEntry("title", "OPS_TEST").containsEntry("body", OPS_EVENT).containsEntry("event_json", chatPayload);
    }

    private static void verifyConflicts(String track, Connection connection, JdbcTemplate db) throws SQLException {
        db.execute("ALTER TABLE workflow_node_run DROP COLUMN error_code");
        db.execute("ALTER TABLE host_security_notification MODIFY COLUMN delivery_receipt_json VARCHAR(500) NULL");
        db.execute("ALTER TABLE ai_chat_attachment MODIFY COLUMN parse_status VARCHAR(31) NULL");
        db.execute("ALTER TABLE ai_chat_attachment MODIFY COLUMN text_pages INT NOT NULL");
        db.execute("ALTER TABLE ai_chat_attachment MODIFY COLUMN total_pages INT DEFAULT 0");
        db.execute("ALTER TABLE ai_ops_notice MODIFY COLUMN event_json VARCHAR(500) NULL");
        db.execute("ALTER TABLE ai_chat_notification MODIFY COLUMN event_json TEXT NOT NULL");
        assertThatThrownBy(() -> StructuredOutcomesMigration.install(connection)).isInstanceOf(SQLException.class)
                .hasMessageContaining("STRUCTURED_OUTCOMES_SCHEMA");
        assertThat(inventory(track, connection)).containsExactlyInAnyOrder(
                "MISSING_COLUMN:workflow_node_run.error_code", "INVALID_COLUMN:host_security_notification.delivery_receipt_json",
                "INVALID_COLUMN:ai_chat_attachment.parse_status", "INVALID_COLUMN:ai_chat_attachment.text_pages",
                "INVALID_COLUMN:ai_chat_attachment.total_pages", "INVALID_COLUMN:ai_ops_notice.event_json",
                "INVALID_COLUMN:ai_chat_notification.event_json");
    }

    private static List<String> inventory(String track, Connection connection) throws SQLException {
        var inventory = "finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(connection)
                : FinalSchemaContract.verifyBusinessActions(connection);
        return inventory.stream().filter(failure -> !failure.contains("ai_ops_follow_up")).toList();
    }
}
