package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AssistantCandidateUpgradeTest {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.83, 1.2.102", "migration, 1.2.112, 1.2.131"})
    void preservesExistingKnowledgePrivatePinsAndWaitingDecisions(String location, String candidate, String latest)
            throws Exception {
        String url = "jdbc:h2:mem:assistant_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        String migrations = "classpath:db/" + location;
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            var before = Flyway.configure().dataSource(url, "sa", "").locations(migrations).target(candidate).load();
            before.migrate();
            assertThat(before.info().current().getVersion().getVersion()).isEqualTo(candidate);
            sql.executeUpdate("""
                    INSERT INTO ai_knowledge_base(id,scope,owner_user_id,name) VALUES ('kb_legacy','USER',42,'Legacy')
                    """);
            String text = "Preamble\r\n## First\r\nOriginal\r\n## Second\r\nLast line";
            try (var statement = connection.prepareStatement("""
                    INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,content,version,updated_at)
                    VALUES ('entry_legacy','kb_legacy','Runbook',?,17,'2026-11-01 01:22:33.123456')
                    """)) {
                statement.setString(1, text);
                statement.executeUpdate();
            }
            sql.executeUpdate("""
                    INSERT INTO ai_session_summary(session_id,user_id,summary,outcome,pinned_at,origin_session_id,created_at,updated_at)
                    VALUES ('pin_legacy',42,'private-pin','PINNED',CURRENT_TIMESTAMP(6),'chat_legacy',
                            CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                    """);
            sql.executeUpdate("""
                    INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                        wait_ref,pending_tool_call_id,pending_tool_name,state,payload_version,payload_json,
                        context_fingerprint,expires_at)
                    VALUES ('old','chat_legacy',42,'original','MAIN','RISK_CONFIRMATION','approval','call',
                        'executeScript','WAITING',1,'{"payloadVersion":1}','legacy','2030-12-31 23:59:59')
                    """);
            var after = Flyway.configure().dataSource(url, "sa", "").locations(migrations).load();
            assertThat(after.migrate().migrationsExecuted).isEqualTo(19);
            assertThat(after.info().current().getVersion().getVersion()).isEqualTo(latest);
            after.validate();
            assertThat(after.migrate().migrationsExecuted).isZero();
            for (String table : java.util.List.of("ai_chat_human_turn", "ai_chat_scan_action", "ai_knowledge_connector",
                    "ai_chat_delivery_receipt")) {
                try (var rows = sql.executeQuery("SELECT COUNT(*) FROM " + table)) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).as(table).isZero();
                }
            }
            try (var rows = sql.executeQuery("""
                    SELECT content,version,updated_at FROM ai_knowledge_entry WHERE knowledge_base_id='kb_legacy'
                    """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo(text);
                assertThat(rows.getLong(2)).isEqualTo(17);
                assertThat(rows.getTimestamp(3).toLocalDateTime()).hasToString("2026-11-01T01:22:33.123456");
                assertThat(rows.next()).isFalse();
            }
            try (var rows = sql.executeQuery("""
                    SELECT summary,user_id,origin_session_id,pinned_at FROM ai_session_summary WHERE session_id='pin_legacy'
                    """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("private-pin");
                assertThat(rows.getLong(2)).isEqualTo(42);
                assertThat(rows.getString(3)).isEqualTo("chat_legacy");
                assertThat(rows.getTimestamp(4)).isNotNull();
            }
            try (var rows = sql.executeQuery("""
                    SELECT state,payload_version,payload_json,answer_json FROM ai_chat_continuation WHERE wait_ref='approval'
                    """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("WAITING");
                assertThat(rows.getInt(2)).isOne();
                assertThat(rows.getString(3)).isEqualTo("{\"payloadVersion\":1}");
                assertThat(rows.getString(4)).isNull();
            }
        }
    }
}
