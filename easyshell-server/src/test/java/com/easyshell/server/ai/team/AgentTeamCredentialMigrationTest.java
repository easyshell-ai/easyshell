package com.easyshell.server.ai.team;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class AgentTeamCredentialMigrationTest {
    @Test void partialTriggerFailureCanReenterWithoutReplacingReferenceOrVersion() throws Exception {
        var source=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.7").load().migrate();
        var migration=new db.migration.V1_2_7_1__agent_team_credential_seed();
        try(var real=source.getConnection()) {
            var failing=(java.sql.Connection)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{java.sql.Connection.class},(proxy,method,args)-> {
                try {
                    if(method.getName().equals("createStatement")) {
                        var statement=real.createStatement();
                        return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{java.sql.Statement.class},(p,m,a)-> {
                            if(m.getName().equals("execute") && ((String)a[0]).startsWith("CREATE TRIGGER")) throw new java.sql.SQLException("synthetic trigger failure");
                            try { return m.invoke(statement,a); } catch(java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                        });
                    }
                    return method.invoke(real,args);
                } catch(java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
            });
            org.flywaydb.core.api.migration.Context bad=context(failing);
            assertThatThrownBy(()->migration.migrate(bad)).hasMessageContaining("synthetic trigger failure");
            var j=new JdbcTemplate(source);
            String ref=j.queryForObject("SELECT credential_ref FROM ai_team_credential_metadata",String.class);
            String version=UUID.randomUUID().toString();
            j.update("UPDATE ai_team_credential_metadata SET credential_version=?",version);
            migration.migrate(context(real));
            migration.migrate(context(real));
            assertThat(j.queryForObject("SELECT credential_ref FROM ai_team_credential_metadata",String.class)).isEqualTo(ref);
            assertThat(j.queryForObject("SELECT credential_version FROM ai_team_credential_metadata",String.class)).isEqualTo(version);
            for(String invalid:java.util.List.of("","invalid",UUID.randomUUID().toString().toUpperCase(java.util.Locale.ROOT),"00000000-0000-0000-0000-00000000000z")) {
                assertThatThrownBy(()->j.update("UPDATE ai_team_credential_metadata SET credential_version=?",invalid)).isInstanceOf(Exception.class);
            }
        }
    }
    private static org.flywaydb.core.api.migration.Context context(java.sql.Connection c) {
        return (org.flywaydb.core.api.migration.Context)java.lang.reflect.Proxy.newProxyInstance(AgentTeamCredentialMigrationTest.class.getClassLoader(),new Class[]{org.flywaydb.core.api.migration.Context.class},(p,m,a)->m.getName().equals("getConnection")?c:null);
    }
    @Test void upgradeSeedsUniqueOpaqueReferenceWithoutGuessingCredentialVersion() {
        var source=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.6.1").load().migrate();
        var j=new JdbcTemplate(source);
        j.update("INSERT INTO system_config(config_key,config_value) VALUES('ai.openai.api-key','synthetic-existing-value')");
        var flyway=Flyway.configure().dataSource(source).target("1.2.7.1").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(2);
        String ref=j.queryForObject("SELECT credential_ref FROM ai_team_credential_metadata",String.class);
        assertThat(UUID.fromString(ref).version()).isEqualTo(4);
        assertThat(j.queryForObject("SELECT credential_version FROM ai_team_credential_metadata",String.class)).isNull();
        assertThat(j.queryForObject("SELECT config_value FROM system_config WHERE config_key='ai.openai.api-key'",String.class)).isEqualTo("synthetic-existing-value");
        String version=UUID.randomUUID().toString();
        j.update("UPDATE ai_team_credential_metadata SET credential_version=? WHERE config_key='ai.openai.api-key'",version);
        assertThat(j.queryForObject("SELECT credential_version FROM ai_team_credential_metadata",String.class)).isEqualTo(version);
        j.update("UPDATE ai_team_credential_metadata SET credential_version=NULL");
        assertThatThrownBy(()->j.update("UPDATE ai_team_credential_metadata SET credential_ref=?",UUID.randomUUID().toString())).hasStackTraceContaining("CREDENTIAL_METADATA_IMMUTABLE");
        assertThatThrownBy(()->j.update("UPDATE ai_team_credential_metadata SET config_key='AI.openai.api-key'")).hasStackTraceContaining("CREDENTIAL_METADATA_IMMUTABLE");
        assertThatThrownBy(()->j.update("DELETE FROM ai_team_credential_metadata")).hasStackTraceContaining("CREDENTIAL_METADATA_RETAINED");
        for(String key:java.util.List.of("AI.openai.api-key","ai.openai.api-key ","ai.openai.api-kéy","ai.other.api-key")) {
            assertThatThrownBy(()->j.update("INSERT INTO ai_team_credential_metadata(config_key,credential_ref) VALUES(?,?)",key,UUID.randomUUID().toString())).isInstanceOf(Exception.class);
        }
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(j.queryForObject("SELECT credential_ref FROM ai_team_credential_metadata",String.class)).isEqualTo(ref);
        var other=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(other).target("1.2.7.1").load().migrate();
        assertThat(new JdbcTemplate(other).queryForObject("SELECT credential_ref FROM ai_team_credential_metadata",String.class)).isNotEqualTo(ref);
    }
}
