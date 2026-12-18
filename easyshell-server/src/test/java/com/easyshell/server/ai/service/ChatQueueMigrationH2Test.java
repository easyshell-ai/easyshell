package com.easyshell.server.ai.service;

import db.support.FinalSchemaContract;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Chat queue schema and repository")
class ChatQueueMigrationH2Test {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.19, 1.2.89, 1.2.97, 1.2.100", "migration, 1.2.49, 1.2.118, 1.2.126, 1.2.129"})
    void preservesLegacyDeliveryAndNeverInventsOwnership(String track, String beforeDelivery,
                                                         String beforeClaims, String beforeDigest, String latest) throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:queue_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        String path = "classpath:db/" + track;
        var jdbc = new JdbcTemplate(dataSource);
        try (var connection = dataSource.getConnection()) {
            Flyway.configure().dataSource(dataSource).locations(path).target(beforeDelivery).load().migrate();
            jdbc.update("INSERT INTO ai_chat_queued_message(id,session_id,user_id,request_json,state) "
                    + "VALUES(10,'legacy',9,'{}','PENDING')");
            Flyway.configure().dataSource(dataSource).locations(path).target(beforeClaims).load().migrate();
            jdbc.update("""
                    INSERT INTO ai_chat_queued_message(id,session_id,user_id,request_json,state,delivery,updated_at)
                    VALUES(11,'legacy',9,'{}','SENDING','queue','2020-01-01'),
                          (12,'legacy',9,'{}','SENDING','steer','2020-01-01'),
                          (13,'legacy',9,'{}','FAILED','queue','2020-01-01'),
                          (14,'legacy',9,'{}','SENDING','queue','2020-01-01')
                    """);
            jdbc.update("""
                    INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state,run_id,session_id)
                    VALUES(9,?,'ABANDONED','UNKNOWN',NULL,NULL),(9,?,?,'ASSOCIATED','run','legacy'),
                          (9,?,?,'UNKNOWN',NULL,NULL)
                    """, AiChatSubmissionService.queueKeyDigest(10), AiChatSubmissionService.queueKeyDigest(11),
                    "b".repeat(64), AiChatSubmissionService.queueKeyDigest(13), "c".repeat(64));
            jdbc.update("""
                    INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,run_id,status)
                    VALUES('ops_config_auto_4_legacy',21,3,9,'setup','WAITING'),('later',21,4,9,'new','COMPLETED')
                    """);
            jdbc.update("""
                    INSERT INTO ai_ops_plan_submission(actor_id,key_digest,request_digest,plan_id) VALUES(9,?,?,21)
                    """, "a".repeat(64), "b".repeat(64));
            jdbc.execute("ALTER TABLE ai_ops_start ADD COLUMN trigger_kind VARCHAR(24) NULL");
            jdbc.execute("ALTER TABLE ai_ops_plan_submission ADD COLUMN submitted_version BIGINT NULL");
            jdbc.execute("ALTER TABLE ai_chat_submission ADD COLUMN review_from_session_id VARCHAR(64) NULL");
            jdbc.execute("ALTER TABLE ai_chat_queued_message ADD COLUMN offered_as VARCHAR(16) NULL");
            var previous = Flyway.configure().dataSource(dataSource).locations(path).target(beforeDigest).load();
            assertThat(previous.migrate().migrationsExecuted).isEqualTo(8);
            assertThat(jdbc.queryForList("SELECT * FROM ai_chat_input")).isEmpty();
            jdbc.update("""
                    INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,
                        delivery,message_id,queue_item_id,offered_as,send_now)
                    VALUES('legacy','run',9,9,'CHAT','STEER',71,72,'steer',FALSE)
                    """);
            assertThat("finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(connection)
                    : FinalSchemaContract.verifyBusinessActions(connection))
                    .contains("MISSING_COLUMN:ai_chat_input.delivered_digest");
            var upgrade = Flyway.configure().dataSource(dataSource).locations(path).load();
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(3);
            assertThat(upgrade.info().current().getVersion().getVersion()).isEqualTo(latest);
            upgrade.validate();
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            assertThat("finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(connection)
                    : FinalSchemaContract.verifyBusinessActions(connection)).isEmpty();
            assertThat(jdbc.queryForList("""
                    SELECT run_id FROM ai_ops_start WHERE trigger_kind IS NULL AND requested_by IS NULL
                    AND wake_version IS NULL ORDER BY start_order
                    """, String.class)).containsExactly("setup", "new");
            assertThat(jdbc.queryForList("""
                    SELECT plan_id FROM ai_ops_plan_submission WHERE actor_id=9 AND submitted_version IS NULL
                    AND configuration_session_id IS NULL AND key_digest=? AND request_digest=?
                    """, Long.class, "a".repeat(64), "b".repeat(64))).containsExactly(21L);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_chat_submission WHERE queue_binding IS NULL AND review_from_session_id IS NULL
                        AND review_incident_ref IS NULL
                    """, Integer.class)).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_queued_message WHERE claim_token IS NULL",
                    Integer.class)).isEqualTo(5);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_chat_queued_message WHERE offered_as IS NULL AND send_now IS NULL
                    """, Integer.class)).isEqualTo(5);
            assertThat(jdbc.queryForList("SELECT message_id FROM ai_chat_input WHERE delivered_digest IS NULL",
                    Long.class)).containsExactly(71L);
            try (var column = connection.getMetaData().getColumns(null, connection.getSchema(), "ai_chat_input", "delivered_digest")) {
                assertThat(column.next()).isTrue();
                assertThat(column.getInt("DATA_TYPE")).isEqualTo(java.sql.Types.CHAR);
                assertThat(column.getInt("COLUMN_SIZE")).isEqualTo(64);
                assertThat(column.getInt("NULLABLE")).isEqualTo(java.sql.DatabaseMetaData.columnNullable);
            }
            var repository = new AiChatQueueRepository(jdbc);
            assertThat(repository.edit(10, 9, "{}")).isZero();
            assertThat(repository.take(10, 9)).isFalse();
            assertThat(repository.claimQueue(repository.find(10, 9).orElseThrow())).isNull();
            assertThat(repository.completeTaken(11, 9)).isZero();
            assertThat(repository.releaseTaken(11, 9)).isZero();
            var stale = repository.staleSending();
            assertThat(stale).hasSize(2);
            stale.forEach(row -> repository.reconcile(row, true));
            assertThat(repository.find(11, 9).orElseThrow().state()).isEqualTo("FAILED");
            assertThat(repository.find(12, 9).orElseThrow().state()).isEqualTo("SENDING");
            assertThat(repository.find(14, 9).orElseThrow().state()).isEqualTo("FAILED");
            assertThat(repository.retry(14, 9)).isOne();
            assertThat(repository.delete(14, 9)).isOne();
            for (long id : new long[]{10, 11, 13}) assertThat(repository.retry(id, 9)).isZero();
            deliveryColumnDefaultsQueueAndBackfillsLegacyRows(jdbc);
            insertClaimCompleteAndOrdering(repository);
            releaseRetriesWithBackoffAndStaysPending(repository);
        }
    }

    private void insertClaimCompleteAndOrdering(AiChatQueueRepository repository) {
        long first = repository.insert("chat_1", 9L, "127.0.0.1", "{\"message\":\"one\"}", Instant.now());
        long second = repository.insert("chat_1", 9L, "127.0.0.1", "{\"message\":\"two\"}", Instant.now());

        assertThat(repository.list(9L, "chat_1")).extracting(AiChatQueueRepository.Row::id)
                .containsExactly(first, second);
        assertThat(repository.pendingCount("chat_1", 9L)).isEqualTo(2);
        var row = repository.find(first, 9).orElseThrow();
        var claim = repository.claimQueue(row);
        assertThat(claim).isNotNull();
        assertThat(repository.claimQueue(row)).isNull();
        assertThat(repository.due(Instant.now().plusSeconds(1), 10))
                .extracting(AiChatQueueRepository.Row::id).containsExactly(second);
        assertThat(repository.complete(claim)).isEqualTo(1);
        assertThat(repository.list(9L, "chat_1")).extracting(AiChatQueueRepository.Row::id)
                .containsExactly(second);
        assertThat(repository.delete(second, 9)).isOne();
    }

    private void deliveryColumnDefaultsQueueAndBackfillsLegacyRows(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT delivery FROM ai_chat_queued_message "
                + "WHERE id=10", String.class)).isEqualTo("queue");
        jdbc.update("INSERT INTO ai_chat_queued_message"
                + "(session_id,user_id,source_ip,request_json,state) "
                + "VALUES ('chat_new',9,'127.0.0.1','{}','PENDING')");
        assertThat(jdbc.queryForObject("SELECT delivery FROM ai_chat_queued_message "
                + "WHERE session_id='chat_new'", String.class)).isEqualTo("queue");
        jdbc.update("DELETE FROM ai_chat_queued_message WHERE session_id='chat_new'");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO ai_chat_queued_message"
                                + "(session_id,user_id,source_ip,request_json,state,delivery) "
                                + "VALUES ('chat_bad',9,'127.0.0.1','{}','PENDING','other')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void releaseRetriesWithBackoffAndStaysPending(AiChatQueueRepository repository) {
        long id = repository.insert("chat_1", 9L, "127.0.0.1", "{\"message\":\"one\"}", Instant.now());
        assertThat(repository.hasActiveRun("chat_1")).isFalse();
        var claim = repository.claimQueue(repository.find(id, 9).orElseThrow());
        repository.release(claim, Instant.now().plusSeconds(30), "busy");
        var row = repository.find(id, 9L).orElseThrow();
        assertThat(row.state()).isEqualTo("PENDING");
        assertThat(row.attempts()).isEqualTo(1);
        assertThat(row.lastError()).isEqualTo("busy");
        assertThat(repository.due(Instant.now(), 10)).isEmpty();
    }
}
