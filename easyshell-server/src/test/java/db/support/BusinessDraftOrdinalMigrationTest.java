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

class BusinessDraftOrdinalMigrationTest {
    private static final String ALTER = "ALTER TABLE ai_chat_business_draft ";
    private static final String INSERT = """
            INSERT INTO ai_chat_business_draft(draft_id,actor_id,submission_digest,step_key,step_ordinal,
                session_id,turn_id,run_id,user_message_id,fields_json,targets_json,business_id)
            VALUES(?,42,REPEAT('a',64),?,?,'chat','turn','producer',1,'{}','[]',?)
            """;

    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.101, 1.2.102", "migration, 1.2.130, 1.2.131"})
    void upgradesMixedDraftsAndResumesCommittedSteps(String track, String prior, String target) throws SQLException {
        var source = new DriverManagerDataSource("jdbc:h2:mem:ordinal_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        String path = "classpath:db/" + track;
        try (var connection = source.getConnection()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            Flyway.configure().dataSource(source).locations(path).target(prior).load().migrate();
            seed(db);
            assertThat(inventory(track, connection)).contains("MISSING_COLUMN:ai_chat_business_draft.step_ordinal",
                    "LEGACY_UNIQUE_SLOT:ai_chat_business_draft.actor_id,submission_digest,step_key");
            if ("migration".equals(track)) {
                db.execute(ALTER + "ADD COLUMN step_ordinal INT NULL");
                db.update("UPDATE ai_chat_business_draft SET step_ordinal=1 WHERE id<200");
                assertThat(inventory(track, connection)).contains("INVALID_COLUMN:ai_chat_business_draft.step_ordinal");
            }
            var upgrade = Flyway.configure().dataSource(source).locations(path).target(target).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(upgrade.info().current().getVersion().getVersion()).isEqualTo(target);
            assertThat(upgrade.info().current().getChecksum()).isNotNull();
            upgrade.validate();
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForList("""
                    SELECT CONCAT(draft_id,':',step_key,':',step_ordinal) FROM ai_chat_business_draft
                    WHERE actor_id IN (42,43) ORDER BY id
                    """, String.class)).containsExactly("first:SECURITY_SCAN:1", "other:OPS_PLAN:1", "actor:OPS_PLAN:1",
                    "second:OPS_PLAN:2", "third:MANUAL_PLAN:3");
            assertThat(db.queryForObject("""
                    SELECT COUNT(*) FROM ai_chat_business_draft WHERE actor_id>43 AND step_ordinal=1
                    """, Integer.class)).isEqualTo(128);
            assertThat(db.queryForObject("""
                    SELECT r.business_id FROM ai_chat_draft_receipt r JOIN ai_chat_business_draft d ON d.draft_id=r.draft_id
                    WHERE d.step_ordinal=2 AND d.step_key=r.step_key AND d.business_id=r.business_id
                    """, Long.class)).isEqualTo(12L);

            var latest = Flyway.configure().dataSource(source).locations(path).load();
            latest.migrate();
            assertThat(inventory(track, connection)).isEmpty();

            // A crash after the new key but before dropping the old one must still finish the cutover.
            db.execute(ALTER + "ADD CONSTRAINT uk_business_draft_step UNIQUE(actor_id,submission_digest,step_key)");
            assertThat(inventory(track, connection)).containsExactly(
                    "LEGACY_UNIQUE_SLOT:ai_chat_business_draft.actor_id,submission_digest,step_key");
            BusinessDraftOrdinalMigration.install(connection);
            assertThat(inventory(track, connection)).isEmpty();
            db.update(INSERT, "another", "OPS_PLAN", 7, 13);
            db.update(INSERT, "again", "OPS_PLAN", 8, 14);
            assertThatThrownBy(() -> db.update(INSERT, "collision", "SECURITY_SCAN", 7, null))
                    .isInstanceOf(DuplicateKeyException.class);
            assertThatThrownBy(() -> db.update(INSERT, "result", "OPS_PLAN", 9, 12))
                    .isInstanceOf(DuplicateKeyException.class);
            for (Integer invalid : new Integer[]{null, 0, -1}) {
                assertThatThrownBy(() -> db.update(INSERT, "invalid", "OPS_PLAN", invalid, null))
                        .isInstanceOf(DataIntegrityViolationException.class);
            }
            BusinessDraftOrdinalMigration.install(connection);
            assertThat(latest.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForList("""
                    SELECT step_ordinal FROM ai_chat_business_draft WHERE actor_id=42 AND submission_digest=REPEAT('a',64)
                        AND step_key='OPS_PLAN' ORDER BY step_ordinal
                    """, Integer.class)).containsExactly(2, 7, 8);
            verifyConflicts(track, connection, db);
        }
    }

    private static void seed(JdbcTemplate db) {
        db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(42,'owner','unused','USER',1)");
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',42,'chat',2)");
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content)
                VALUES(1,'chat','user','request'),(2,'chat','assistant','forms')
                """);
        db.update("""
                INSERT INTO ai_chat_business_draft(id,draft_id,actor_id,submission_digest,step_key,session_id,turn_id,
                    run_id,user_message_id,assistant_message_id,fields_json,targets_json,business_id,business_digest)
                VALUES(300,'third',42,REPEAT('a',64),'MANUAL_PLAN','chat','t','r',1,2,'{}','[]',NULL,NULL),
                      (1,'first',42,REPEAT('a',64),'SECURITY_SCAN','chat','t','r',1,2,'{}','[]',12,REPEAT('a',64)),
                      (2,'other',42,REPEAT('b',64),'OPS_PLAN','chat','t','r',1,2,'{}','[]',NULL,NULL),
                      (3,'actor',43,REPEAT('a',64),'OPS_PLAN','chat','t','r',1,2,'{}','[]',NULL,NULL),
                      (200,'second',42,REPEAT('a',64),'OPS_PLAN','chat','t','r',1,2,'{}','[]',12,REPEAT('b',64))
                """);
        db.update("""
                INSERT INTO ai_chat_business_draft(id,draft_id,actor_id,submission_digest,step_key,session_id,turn_id,
                    run_id,user_message_id,fields_json,targets_json)
                SELECT x+10,CONCAT('filler-',x),x+100,REPEAT('a',64),'OPS_PLAN','chat','t','r',1,'{}','[]'
                FROM system_range(1,128) AS filler(x)
                """);
        db.update("""
                INSERT INTO ai_chat_draft_receipt(draft_id,actor_id,session_id,turn_id,producer_run_id,assistant_message_id,
                    step_key,draft_version,business_id,business_digest,receipt_json)
                VALUES('second',42,'chat','t','r',2,'OPS_PLAN',1,12,REPEAT('b',64),'{}')
                """);
    }

    private static void verifyConflicts(String track, Connection connection, JdbcTemplate db) throws SQLException {
        db.execute(ALTER + "DROP CONSTRAINT ck_business_draft_ordinal");
        db.execute(ALTER + "ADD CONSTRAINT ck_business_draft_ordinal CHECK(step_ordinal>=0)");
        assertThat(inventory(track, connection)).contains("INVALID_CHECK:ai_chat_business_draft.ck_business_draft_ordinal");
        assertThatThrownBy(() -> BusinessDraftOrdinalMigration.install(connection)).isInstanceOf(SQLException.class);
        db.execute(ALTER + "DROP CONSTRAINT ck_business_draft_ordinal");
        db.execute(ALTER + "DROP CONSTRAINT uk_business_draft_ordinal");
        db.execute(ALTER + "DROP CONSTRAINT uk_business_draft_result");
        db.execute(ALTER + "MODIFY COLUMN step_ordinal BIGINT NOT NULL");
        db.execute(ALTER + "ADD CONSTRAINT uk_business_draft_ordinal UNIQUE(actor_id,step_ordinal,submission_digest)");
        assertThat(inventory(track, connection)).contains("INVALID_COLUMN:ai_chat_business_draft.step_ordinal",
                "MISSING_CHECK:ai_chat_business_draft.ck_business_draft_ordinal",
                "MISSING_UNIQUE_SLOT:ai_chat_business_draft.actor_id,submission_digest,step_ordinal",
                "MISSING_UNIQUE_SLOT:ai_chat_business_draft.step_key,business_id");
        assertThatThrownBy(() -> BusinessDraftOrdinalMigration.install(connection)).isInstanceOf(SQLException.class);
    }

    private static List<String> inventory(String track, Connection connection) throws SQLException {
        return "finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(connection)
                : FinalSchemaContract.verifyBusinessActions(connection);
    }
}
