package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSessionVO.OpsSession;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ChatBusinessProjectionTest {
    @Test
    void readsOnlyRequestedRowsInBatchesIncludingOrphanedIncidentsAndReservedInvestigations() {
        var statements = new AtomicInteger();
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "") {
            @Override
            public Connection getConnection() throws SQLException {
                statements.incrementAndGet();
                return super.getConnection();
            }
        });
        var business = new ChatBusinessProjection(jdbc);
        var ids = new ArrayList<>(List.of("ops_incident_1", "ops_config_2", "scan_3", "setup", "lost-start",
                "lost-event", "archived-scan", "active", "reserved"));
        IntStream.rangeClosed(1, 492).forEach(i -> ids.add("ordinary-" + i));
        jdbc.batchUpdate("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,7,'title',0)",
                ids.stream().map(id -> new Object[]{id}).toList());
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status)
                VALUES('setup',1,1,NULL,7,'PENDING'),('lost-event',1,1,22,7,'COMPLETED')
                """);
        jdbc.update("""
                INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(1,1,1,1,7,'{}','FIRING','lost-start','{}','{}','[]',NOW(),NOW())
                """);
        var digest = "a".repeat(64);
        jdbc.update("""
                INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,active_session_id,
                    submission_key_digest,request_digest,status,request_snapshot_json)
                VALUES('MANUAL',7,'archived-scan',NULL,?,?,'COMPLETED','{}'),
                      ('MANUAL',7,'other','active',?,?,'RUNNING','{}')
                """, digest, digest, "b".repeat(64), digest);
        jdbc.update("""
                INSERT INTO ai_chat_scan_action(action_id,actor_id,submission_digest,step_key,session_id,turn_id,
                    message_id,input_digest,targets_json,investigation_session_id)
                VALUES('action',7,?,'scan','scan_3','turn',1,?,'[]','reserved')
                """, digest, digest);
        jdbc.update("UPDATE ai_chat_session SET parent_session_id='ops_config_2' WHERE id='archived-scan'");
        statements.set(0);
        assertThat(business.readAll(List.of())).isEmpty();
        var views = business.readAll(ids);
        assertThat(statements).hasValue(2);
        assertThat(views).containsOnlyKeys(ids);
        for (String id : List.of("ops_incident_1", "ops_config_2", "scan_3", "ordinary-492")) {
            assertThat(views.get(id)).isEqualTo(ChatBusinessProjection.View.NONE);
        }
        assertThat(views.get("setup").opsSession()).isEqualTo(OpsSession.CONFIGURATION);
        for (String id : List.of("lost-start", "lost-event")) {
            assertThat(views.get(id).opsSession()).isEqualTo(OpsSession.INCIDENT);
        }
        for (String id : List.of("archived-scan", "active", "reserved")) {
            assertThat(views.get(id).securityInvestigation()).isTrue();
        }
        assertThat(business.readAll(List.of("setup"))).containsOnlyKeys("setup");
    }
}
