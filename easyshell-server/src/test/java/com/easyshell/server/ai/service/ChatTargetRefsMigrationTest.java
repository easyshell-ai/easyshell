package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

class ChatTargetRefsMigrationTest {
    @Test void upgradePreservesOldMessagesWithoutInventingReferences() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:refs_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE ai_chat_message (id BIGINT PRIMARY KEY, content MEDIUMTEXT NOT NULL)");
        jdbc.update("INSERT INTO ai_chat_message VALUES (1, 'old message')");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V1_2_29__chat_target_refs.sql")).execute(ds);
        assertThat(jdbc.queryForObject("SELECT content FROM ai_chat_message WHERE id=1", String.class))
                .isEqualTo("old message");
        assertThat(jdbc.queryForObject("SELECT server_target_refs_json FROM ai_chat_message WHERE id=1",
                String.class)).isNull();
        jdbc.update("UPDATE ai_chat_message SET server_target_refs_json=? WHERE id=1", "[]");
        assertThat(jdbc.queryForObject("SELECT server_target_refs_json FROM ai_chat_message WHERE id=1",
                String.class)).isEqualTo("[]");
    }
}
