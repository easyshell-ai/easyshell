package com.easyshell.server.ai.resource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.time.*;
import static org.assertj.core.api.Assertions.*;

/** Opt-in only: requires its own fresh guard-only resource proof schema. Never provisions one. */
@EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
class AgentTeamUtcMySqlTest {
    @Test void mysqlNonUtcSessionUsesUtcLeaseExpressionInBothInsertGuards() throws Exception {
        var source=new GuardedResourceMySqlDataSource();
        try(var c=source.getConnection()) {source.requireGuardOnly(c);}
        Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("0").target("1.2.8.1").cleanDisabled(true).load().migrate();
        try(var c=source.getConnection();var s=c.createStatement()) {
            s.execute("SET SESSION time_zone='+08:00'");
            for(boolean future:java.util.List.of(true,false)) {
                try(var p=c.prepareStatement("SELECT CAST(? AS DATETIME(6))>UTC_TIMESTAMP(6)")) {
                    p.setObject(1,LocalDateTime.ofInstant(Instant.now().plusSeconds(future?300:-300),ZoneOffset.UTC));
                    try(var r=p.executeQuery()){assertThat(r.next()).isTrue();assertThat(r.getBoolean(1)).isEqualTo(future);}
                }
            }
            try(var r=s.executeQuery("SELECT ACTION_STATEMENT FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND trigger_name IN ('trg_b3_ai_team_call_insert','trg_b3_ai_chat_message_insert')")) {
                int count=0;
                while(r.next()) {assertThat(r.getString(1)).contains("UTC_TIMESTAMP(6)").doesNotContain("lease_expires_at>CURRENT_TIMESTAMP");count++;}
                assertThat(count).isEqualTo(2);
            }
        }
    }
}
