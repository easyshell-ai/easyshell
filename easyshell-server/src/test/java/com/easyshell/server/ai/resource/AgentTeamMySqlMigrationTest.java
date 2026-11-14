package com.easyshell.server.ai.resource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

/**
 * Native MySQL syntax/invariant proof, opt-in only. Uses the existing guarded resource
 * proof protocol, but MUST run alone against its own fresh guard-only schema; do not
 * reuse the ResourceAgentMySqlTest schema. No provisioning, cleanup or real resources.
 */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_RESOURCE_MYSQL_URL", matches = "(?s).+")
class AgentTeamMySqlMigrationTest {
    @Test void nativeUpgradeExecutesMysqlTriggersAndEnforcesImmutableNullBindingAndAuthors() throws Exception {
        var source = new GuardedResourceMySqlDataSource();
        try (var connection = source.getConnection()) {
            source.requireGuardOnly(connection);
        }
        Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("0")
                .target("1.2.3").cleanDisabled(true).load().migrate();
        var j = new JdbcTemplate(source);
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('legacy',1,'old',0)");
        j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('legacy','assistant','old'),('orphan','tool','old tool')");
        var flyway = Flyway.configure().dataSource(source).target("1.2.4.1").cleanDisabled(true).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(2);
        assertThat(flyway.info().current().getVersion().toString()).isEqualTo("1.2.4.1");
        assertThat(j.queryForObject("SELECT count(*) FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND trigger_name LIKE 'trg_team_%'", Integer.class)).isEqualTo(9);
        assertThat(j.queryForObject("SELECT count(*) FROM ai_chat_message WHERE sender_kind IS NULL AND provenance_type IS NULL", Integer.class)).isEqualTo(2);
        assertThatThrownBy(() -> j.update("UPDATE ai_chat_session SET resource_agent_id='forged' WHERE id='legacy'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("UPDATE ai_chat_message SET sender_user_id=1 WHERE session_id='legacy'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("UPDATE ai_chat_session SET team_enabled_at=CURRENT_TIMESTAMP WHERE id='legacy'")).isInstanceOf(Exception.class);
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,team_schema_version) VALUES('managed',1,'team',0,1)");
        assertThatThrownBy(() -> j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('managed','assistant','fake')")).isInstanceOf(Exception.class);
        // Native unicode_ci comparisons would otherwise fold case, accents and trailing spaces.
        j.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) VALUES('identity','PROFESSIONAL','Registry:Cafe','ACTIVE','Synthetic',CURRENT_TIMESTAMP)");
        for (String key : java.util.List.of("registry:cafe", "Registry:Café", "Registry:Cafe ")) {
            assertThatThrownBy(() -> j.update("UPDATE ai_team_identity SET registration_key=? WHERE id='identity'",key))
                    .hasStackTraceContaining("TEAM_IMMUTABLE");
        }
        j.update("UPDATE ai_chat_session SET team_schema_version=1 WHERE id='legacy'");
        assertThatThrownBy(() -> j.update("UPDATE ai_chat_message SET process_data='late callback' WHERE session_id='legacy'"))
                .hasStackTraceContaining("TEAM_PROVENANCE_REQUIRED");
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,archived_at) VALUES('archived',1,'old',0,CURRENT_TIMESTAMP)");
        assertThatThrownBy(() -> j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('archived','assistant','late insert')"))
                .hasStackTraceContaining("SESSION_ARCHIVED");
        assertThat(flyway.migrate().migrationsExecuted).isZero();
    }
}
