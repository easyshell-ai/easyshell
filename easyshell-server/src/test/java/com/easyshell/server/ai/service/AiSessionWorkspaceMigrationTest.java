package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AiSessionWorkspaceMigrationTest {
    @Test void migrationKeepsLegacySessionsGlobalAndClusterDeletionRetainsHistory() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:workspace_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE cluster (id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE ai_chat_session (id VARCHAR(64) PRIMARY KEY, "
                + "updated_at TIMESTAMP, resource_agent_id VARCHAR(64))");
        jdbc.update("INSERT INTO ai_chat_session (id, resource_agent_id) VALUES ('legacy', 'resource')");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V1_2_26__chat_session_workspace.sql")).execute(ds);

        assertThat(jdbc.queryForObject("SELECT workspace_cluster_id FROM ai_chat_session WHERE id='legacy'",
                Long.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT resource_agent_id FROM ai_chat_session WHERE id='legacy'",
                String.class)).isEqualTo("resource");
        jdbc.update("INSERT INTO cluster (id) VALUES (41)");
        jdbc.update("INSERT INTO ai_chat_session (id, workspace_cluster_id) VALUES ('root', 41), ('child', 41)");
        jdbc.update("DELETE FROM cluster WHERE id=41");
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_session WHERE workspace_cluster_id=41 ORDER BY id",
                String.class)).containsExactly("child", "root");
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_session WHERE workspace_cluster_id IS NULL",
                String.class)).containsExactly("legacy");
    }
}
