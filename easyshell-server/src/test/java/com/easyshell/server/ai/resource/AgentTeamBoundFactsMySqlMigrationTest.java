package com.easyshell.server.ai.resource;

import db.migration.V1_2_11_1__agent_team_bound_facts_guards;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.assertj.core.api.Assertions.*;

/** Opt-in native DDL/definition proof on a dedicated guard-only schema. No provisioning or cleanup. */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_RESOURCE_MYSQL_URL", matches = "(?s).+")
class AgentTeamBoundFactsMySqlMigrationTest {
    @Test void upgradeChecksActualPreviousHashesAndRetainsCallMessageAndRetentionGuards() throws Exception {
        var source = new GuardedResourceMySqlDataSource();
        try (var c = source.getConnection()) { source.requireGuardOnly(c); }
        Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("0")
                .target("1.2.11").cleanDisabled(true).load().migrate();
        try (var c = source.getConnection()) {
            for (var entry : V1_2_11_1__agent_team_bound_facts_guards.previousMysqlTriggerHashes().entrySet()) {
                try (var p = c.prepareStatement("SELECT ACTION_STATEMENT FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND trigger_name=?")) {
                    p.setString(1, entry.getKey());
                    try (var r = p.executeQuery()) {
                        assertThat(r.next()).isTrue();
                        assertThat(V1_2_11_1__agent_team_bound_facts_guards.definitionHash(r.getString(1))).isEqualTo(entry.getValue());
                    }
                }
            }
        }
        Flyway.configure().dataSource(source).target("1.2.11.1").cleanDisabled(true).load().migrate();
        try (var c = source.getConnection(); var s = c.createStatement()) {
            try (var r = s.executeQuery("SELECT count(*) FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND trigger_name LIKE 'trg_b4_%'")) {
                assertThat(r.next()).isTrue(); assertThat(r.getInt(1)).isEqualTo(14);
            }
            try (var r = s.executeQuery("SELECT trigger_name FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND trigger_name IN ('trg_b3_ai_team_call_insert','trg_b3_ai_chat_message_insert','trg_model_input_delete','trg_model_input_immutable')")) {
                var names = new java.util.HashSet<String>(); while (r.next()) names.add(r.getString(1));
                assertThat(names).containsExactlyInAnyOrder("trg_b3_ai_team_call_insert", "trg_b3_ai_chat_message_insert", "trg_model_input_delete", "trg_model_input_immutable");
            }
        }
    }
}
