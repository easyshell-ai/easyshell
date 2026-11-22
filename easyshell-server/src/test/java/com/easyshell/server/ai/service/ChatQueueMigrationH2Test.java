package com.easyshell.server.ai.service;

import db.support.ChatQueueDeliverySchema;
import db.support.ChatQueueSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Chat queue schema and repository")
class ChatQueueMigrationH2Test {
    private AiChatQueueRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:queue_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = dataSource.getConnection()) {
            ChatQueueSchema.install(connection);
            ChatQueueDeliverySchema.install(connection);
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE ai_chat_run_snapshot (run_id VARCHAR(64) NOT NULL, session_id VARCHAR(64) NOT NULL, "
                        + "status VARCHAR(32) NOT NULL, oldest_sequence BIGINT NOT NULL, latest_sequence BIGINT NOT NULL, "
                        + "content LONGTEXT NOT NULL, content_truncated BOOLEAN NOT NULL, events_json LONGTEXT NOT NULL, "
                        + "finished BOOLEAN NOT NULL, assistant_message_id BIGINT NULL)");
                statement.execute("CREATE TABLE ai_chat_continuation (session_id VARCHAR(64) NOT NULL, state VARCHAR(16) NOT NULL)");
            }
        }
        repository = new AiChatQueueRepository(new JdbcTemplate(dataSource));
    }

    @Test
    void insertClaimCompleteAndOrdering() {
        long first = repository.insert("chat_1", 9L, "127.0.0.1", "{\"message\":\"one\"}", Instant.now());
        long second = repository.insert("chat_1", 9L, "127.0.0.1", "{\"message\":\"two\"}", Instant.now());

        assertThat(repository.list(9L, "chat_1")).extracting(AiChatQueueRepository.Row::id)
                .containsExactly(first, second);
        assertThat(repository.pendingCount("chat_1", 9L)).isEqualTo(2);
        assertThat(repository.claim(first)).isTrue();
        assertThat(repository.claim(first)).isFalse();
        assertThat(repository.due(Instant.now().plusSeconds(1), 10))
                .extracting(AiChatQueueRepository.Row::id).containsExactly(second);
        assertThat(repository.complete(first)).isEqualTo(1);
        assertThat(repository.list(9L, "chat_1")).extracting(AiChatQueueRepository.Row::id)
                .containsExactly(second);
    }

    @Test
    @DisplayName("delivery defaults new rows to queue and backfills existing rows")
    void deliveryColumnDefaultsQueueAndBackfillsLegacyRows() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:queue_delivery_" + UUID.randomUUID()
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = dataSource.getConnection()) {
            ChatQueueSchema.install(connection);
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO ai_chat_queued_message"
                        + "(session_id,user_id,source_ip,request_json,state) "
                        + "VALUES ('chat_legacy',9,'127.0.0.1','{}','PENDING')");
            }
            ChatQueueDeliverySchema.install(connection);
        }
        var jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT delivery FROM ai_chat_queued_message "
                + "WHERE session_id='chat_legacy'", String.class)).isEqualTo("queue");
        jdbc.update("INSERT INTO ai_chat_queued_message"
                + "(session_id,user_id,source_ip,request_json,state) "
                + "VALUES ('chat_new',9,'127.0.0.1','{}','PENDING')");
        assertThat(jdbc.queryForObject("SELECT delivery FROM ai_chat_queued_message "
                + "WHERE session_id='chat_new'", String.class)).isEqualTo("queue");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO ai_chat_queued_message"
                                + "(session_id,user_id,source_ip,request_json,state,delivery) "
                                + "VALUES ('chat_bad',9,'127.0.0.1','{}','PENDING','other')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void releaseRetriesWithBackoffAndStaysPending() {
        long id = repository.insert("chat_1", 9L, "127.0.0.1", "{\"message\":\"one\"}", Instant.now());
        assertThat(repository.hasActiveRun("chat_1")).isFalse();
        repository.claim(id);
        repository.release(id, Instant.now().plusSeconds(30), "busy");
        var row = repository.find(id, 9L).orElseThrow();
        assertThat(row.state()).isEqualTo("PENDING");
        assertThat(row.attempts()).isEqualTo(1);
        assertThat(row.lastError()).isEqualTo("busy");
        assertThat(repository.due(Instant.now(), 10)).isEmpty();
    }
}
