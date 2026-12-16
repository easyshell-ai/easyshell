package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.service.McpAutoApprovalPreference;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.support.ScopedConsentSchema;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScopedConsentMigrationTest {
    @ParameterizedTest
    @CsvSource({"db/finalmigration,1.2.88,1.2.89", "db/migration,1.2.117,1.2.118"})
    void upgradeRetiresActiveAndUnverifiedGrantsOnceWithoutChangingDecisions(
            String location, String previous, String next) throws SQLException {
        var source = new DriverManagerDataSource("jdbc:h2:mem:consents_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        try (var connection = source.getConnection()) {
            verify(source, connection, location, previous, next);
        }
    }

    private void verify(DriverManagerDataSource source, Connection connection, String location,
                        String previous, String next) throws SQLException {
        Flyway.configure().dataSource(source).locations("classpath:" + location).target(previous).load().migrate();
        var jdbc = new JdbcTemplate(source);
        var store = new AiOpsRepairStore(jdbc, new ObjectMapper());
        var legacy = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(77,'operator','unused','USER',1)");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',77,'Session',0)");
        jdbc.update("""
                INSERT INTO system_config(config_key,config_value,config_group)
                VALUES('ai.external-mcp-consent.user.77',?,'ai-mcp-consent')
                """, legacy);
        long active = grant(store, 1, "ACTIVE");
        long revoked = grant(store, 2, "REVOKED");
        long pending = grant(store, 3, "PENDING");
        String evidence = "SELECT * FROM ai_ops_repair_authorization ORDER BY id";
        var before = jdbc.queryForList(evidence);

        var upgrade = Flyway.configure().dataSource(source).locations("classpath:" + location).target(next).load();
        assertThat(upgrade.migrate().migrationsExecuted).isOne();
        assertThat(jdbc.queryForList(evidence)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT config_value FROM system_config WHERE config_key='ai.external-mcp-consent.user.77'",
                String.class)).isEqualTo(legacy);
        assertThat(store.authorization(active, false).orElseThrow().currentConsent()).isFalse();
        assertThat(store.authorization(revoked, false).orElseThrow().currentConsent()).isFalse();
        assertThat(store.authorization(pending, false).orElseThrow().currentConsent()).isFalse();
        var users = mock(LiteUserAccess.class);
        when(users.requireActive(77L)).thenReturn(new User());
        var mcp = new McpAutoApprovalPreference(jdbc, users, mock(AuditLogService.class));
        assertThat(mcp.get(77L, "chat")).isEqualTo(new McpAutoApprovalPreference.Policy(false, 0));
        assertThat(mcp.matches(77L, "chat", legacy)).isFalse();

        long fresh = grant(store, 4, "ACTIVE");
        mcp.save(77L, "chat", true, 0L, "ip");
        ScopedConsentSchema.retireLegacy(connection);
        assertThat(upgrade.migrate().migrationsExecuted).isZero();
        assertThat(mcp.get(77L, "chat")).isEqualTo(new McpAutoApprovalPreference.Policy(true, 1));
        assertThat(mcp.matches(77L, "chat", legacy)).isFalse();
        assertThat(store.authorization(active, true).orElseThrow().currentConsent()).isFalse();
        assertThat(store.authorization(fresh, true).orElseThrow().currentConsent()).isTrue();
        assertThat(jdbc.queryForList(evidence).subList(0, before.size())).isEqualTo(before);
    }

    private long grant(AiOpsRepairStore store, long origin, String state) {
        return store.insert("""
                INSERT INTO ai_ops_repair_authorization(originating_attempt_id,actor_id,agent_id,generation,state)
                VALUES(?,77,'host',1,?)
                """, origin, state);
    }
}
