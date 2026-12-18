package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ScopedApprovalMigrationTest {
    private static final String PLAN = """
            { "name": "Plan", "enabled": true, "autoConfigure": true, "targetIds": ["api"],
              "autoApproveLevels" : [ "LOW", "HIGH" ], "reasoningEffort":"high",
              "extra": {"autoApproveLevels":["MEDIUM"], "n":1.2345678901234567890123} }
            """;
    private static final String OFF = PLAN.replace("[ \"LOW\", \"HIGH\" ]", "[]");
    private static final String OLD_CONSENT = "bfea69bb-c094-4d3c-8937-6807b86b538c";
    private static final String NEW_CONSENT = "65f5ce77-d45f-42e0-9df6-37c354561749";
    private static final String CUTOFF = "SELECT last_legacy_id FROM ai_ops_repair_consent_cutover WHERE id=1";
    private static final String ENABLE = """
            UPDATE ai_ops_plan SET definition_json=?,approval_revision=approval_revision+1
            WHERE id=1 AND version=13 AND approval_revision=?
            """;

    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.100, 89", "migration, 1.2.129, 128"})
    void emptyChainStartsWithoutInheritedApprovals(String location, String current, int count) throws Exception {
        var source = source();
        try (var connection = source.getConnection()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            var flyway = Flyway.configure().dataSource(source).locations("classpath:db/" + location).load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(count);
            verifySchema(location, current, flyway, connection);
            assertEmptyScopes(db);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM host_security_script_generation", Long.class)).isZero();
            assertThat(db.queryForObject(CUTOFF, Long.class)).isZero();
            db.update("""
                    INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled)
                    VALUES(42,1,'New plan',?,TRUE)
                    """, OFF);
            assertThat(db.queryForObject("SELECT approval_revision FROM ai_ops_plan", Long.class)).isZero();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForObject("SELECT approval_revision FROM ai_ops_plan", Long.class)).isZero();
        }
    }

    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.88, 1.2.100", "migration, 1.2.117, 1.2.129"})
    void upgradeClosesOldApprovalsOnceAndKeepsWorkAndLaterOptIns(String location, String prior, String current)
            throws Exception {
        var source = source();
        String path = "classpath:db/" + location;
        try (var connection = source.getConnection()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            var old = Flyway.configure().dataSource(source).locations(path).target(prior).load();
            old.migrate();
            assertThat(old.info().current().getVersion().getVersion()).isEqualTo(prior);
            seedLegacy(db);
            db.execute("ALTER TABLE dispatch_confirmation ADD COLUMN approved_collector_rule_id BIGINT NULL");
            var work = workAndEvidence(db);
            var grants = db.queryForList("SELECT * FROM ai_ops_repair_authorization ORDER BY id");
            // A MySQL restart can find the covering index already committed, without a history row.
            db.execute("CREATE INDEX idx_chat_session_owner_parent ON ai_chat_session(user_id,parent_session_id,id)");
            db.update("""
                    INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,ai_run_id,ai_turn_id,
                        submission_key_digest,request_digest,status,request_snapshot_json)
                    VALUES('MANUAL',42,'legacy','later-run','later-turn','key','digest','FAILED','{}')
                    """);
            db.update("""
                    INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,definition_snapshot_json)
                    VALUES('historical',42,'manual:old','FAILED','{"manual":true,"executionActor":42}')
                    """);
            db.execute("ALTER TABLE host_security_scan ADD COLUMN first_ai_run_id VARCHAR(64) NULL");
            db.execute("ALTER TABLE ai_schedule_occurrence ADD COLUMN trigger_kind VARCHAR(24) NULL");
            var upgraded = Flyway.configure().dataSource(source).locations(path).load();
            assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(12);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM host_security_script_generation", Long.class)).isZero();
            verifySchema(location, current, upgraded, connection);
            assertThat(Flyway.configure().dataSource(source).locations(path).load().migrate().migrationsExecuted).isZero();

            assertEmptyScopes(db);
            assertThat(workAndEvidence(db)).isEqualTo(work);
            assertThat(db.queryForList("SELECT status FROM dispatch_confirmation WHERE approved_collector_rule_id IS NULL",
                    String.class)).containsExactlyInAnyOrder("pending", "approved");
            assertThat(db.queryForList("SELECT * FROM ai_chat_input")).isEmpty();
            assertThat(db.queryForList("""
                    SELECT ai_run_id FROM host_security_scan WHERE ai_session_id='legacy' AND ai_turn_id='later-turn'
                      AND first_ai_run_id IS NULL AND first_ai_turn_id IS NULL
                    """, String.class)).containsExactly("later-run");
            assertThat(db.queryForList("""
                    SELECT id FROM ai_schedule_occurrence WHERE trigger_kind IS NULL AND requested_by IS NULL
                      AND definition_snapshot_json='{"manual":true,"executionActor":42}'
                    """, String.class)).containsExactly("historical");
            assertThat(db.queryForList("""
                    SELECT session_id FROM ai_ops_start
                    WHERE trigger_kind IS NULL AND requested_by IS NULL AND wake_version IS NULL
                    """, String.class)).containsExactly("configuration");
            assertThat(db.queryForList("SELECT * FROM ai_ops_repair_authorization ORDER BY id")).isEqualTo(grants);
            assertThat(db.queryForObject(CUTOFF, Long.class)).isEqualTo(204L);
            assertThat(db.queryForObject("SELECT config_value FROM system_config WHERE config_key='ai.auto-approve.user.42'",
                    String.class)).isEqualTo("{\"mode\":\"OFF\",\"levels\":[]}");
            assertThat(db.queryForObject("""
                    SELECT config_value FROM system_config WHERE config_key='ai.external-mcp-consent.user.42'
                    """, String.class)).isEqualTo(OLD_CONSENT);
            assertThat(db.queryForList("SELECT definition_json FROM ai_ops_plan WHERE id<=4 ORDER BY id", String.class))
                    .containsExactly(OFF, OFF, "{\"name\":\"Manual\"}", "{\"autoApproveLevels\":[]}");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_ops_plan WHERE approval_revision=1", Integer.class))
                    .isEqualTo(134);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_ops_plan WHERE deleted AND definition_json=?",
                    Integer.class, OFF)).isEqualTo(131);
            assertThat(db.update(ENABLE, PLAN, 0)).isZero();

            String lowOnly = OFF.replace("\"autoApproveLevels\" : []", "\"autoApproveLevels\" : [\"LOW\"]");
            assertThat(db.update(ENABLE, lowOnly, 1)).isOne();
            db.update("""
                    INSERT INTO ai_session_approval(session_id,actor_id,approval_mode,allow_low,allow_medium,allow_high,version)
                    VALUES('chat',42,'BACKEND',TRUE,FALSE,FALSE,1)
                    """);
            db.update("INSERT INTO ai_mcp_session_consent(session_id,actor_id,version,consent_id) VALUES('chat',42,1,?)",
                    NEW_CONSENT);
            // A late receipt can activate an old grant, but must not take it past the original cutoff.
            db.update("UPDATE ai_ops_repair_authorization SET state='ACTIVE',asset_id=77 WHERE id=204");
            db.update("""
                    INSERT INTO ai_ops_repair_authorization(originating_attempt_id,actor_id,agent_id,generation,state,asset_id)
                    VALUES(303,42,'api',7,'ACTIVE',77)
                    """);
            var restarted = Flyway.configure().dataSource(source).locations(path).load();
            assertThat(restarted.migrate().migrationsExecuted).isZero();
            restarted.validate();
            assertThat(workAndEvidence(db)).isEqualTo(work);
            assertThat(db.queryForObject("SELECT definition_json FROM ai_ops_plan WHERE id=1", String.class)).isEqualTo(lowOnly);
            assertThat(db.queryForObject("SELECT approval_revision FROM ai_ops_plan WHERE id=1", Long.class)).isEqualTo(2L);
            assertThat(db.queryForObject("SELECT definition_json FROM ai_ops_plan WHERE id=2", String.class)).isEqualTo(OFF);
            assertThat(db.queryForObject("SELECT approval_mode FROM ai_session_approval WHERE allow_low", String.class))
                    .isEqualTo("BACKEND");
            assertThat(db.queryForObject("SELECT consent_id FROM ai_mcp_session_consent", String.class)).isEqualTo(NEW_CONSENT);
            assertThat(db.queryForObject(CUTOFF, Long.class)).isEqualTo(204L);
            assertThat(db.queryForList("""
                    SELECT originating_attempt_id FROM ai_ops_repair_authorization
                    WHERE state='ACTIVE' AND id > (SELECT last_legacy_id FROM ai_ops_repair_consent_cutover WHERE id=1)
                    """, Long.class)).containsExactly(303L);

            db.execute("DROP INDEX idx_chat_session_owner_parent");
            db.execute("CREATE INDEX idx_chat_session_owner_parent ON ai_chat_session(user_id,id,parent_session_id)");
            assertThat("finalmigration".equals(location) ? FinalSchemaContract.verifyCurrent(connection)
                    : FinalSchemaContract.verifyBusinessActions(connection))
                    .contains("MISSING_INDEX:ai_chat_session.idx_chat_session_owner_parent");
        }
    }

    private static DriverManagerDataSource source() {
        return new DriverManagerDataSource("jdbc:h2:mem:approvals_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    }

    private static void verifySchema(String location, String current, Flyway flyway, Connection connection)
            throws SQLException {
        flyway.validate();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo(current);
        assertThat(flyway.info().current().getChecksum()).isNotNull();
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(FinalSchemaContract.hasIndex(connection, "ai_chat_session", "idx_chat_session_owner_parent",
                false, List.of("user_id", "parent_session_id", "id"))).isTrue();
        assertThat("finalmigration".equals(location) ? FinalSchemaContract.verifyCurrent(connection)
                : FinalSchemaContract.verifyBusinessActions(connection)).isEmpty();
    }

    private static void assertEmptyScopes(JdbcTemplate db) {
        for (String table : List.of("ai_chat_delivery_receipt", "ai_chat_business_draft", "ai_ops_plan_submission", "ai_session_approval",
                "ai_mcp_session_consent")) {
            assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).as(table).isZero();
        }
    }

    private static List<?> workAndEvidence(JdbcTemplate db) {
        return List.of(db.queryForList("""
                        SELECT id,actor_id,version,name,enabled,deleted,wake_enabled,wake_version,created_at,updated_at,
                               reconciliation_error,reconciled_at FROM ai_ops_plan ORDER BY id
                        """),
                db.queryForList("""
                        SELECT session_id,start_order,plan_id,plan_version,incident_id,actor_id,run_id,status,error,
                               claim_token,lease_until,created_at FROM ai_ops_start ORDER BY session_id
                        """),
                db.queryForList("SELECT * FROM dispatch_confirmation ORDER BY id"),
                db.queryForList("SELECT * FROM audit_log ORDER BY id"),
                db.queryForList("SELECT * FROM monitor_delivery"),
                db.queryForList("SELECT * FROM task"), db.queryForList("SELECT * FROM job"));
    }

    private static void seedLegacy(JdbcTemplate db) {
        db.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(42,1,'USER','operator','hash')");
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',42,'Old chat',1)");
        db.update("""
                INSERT INTO system_config(config_key,config_value,config_group) VALUES
                ('ai.auto-approve.user.42','{"mode":"BACKEND","levels":["LOW","HIGH"]}','ai'),
                ('ai.external-mcp-consent.user.42',?,'ai-mcp-consent')
                """, OLD_CONSENT);
        db.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled,deleted,wake_enabled,wake_version,
                                        reconciliation_error,reconciled_at,updated_at) VALUES
                (1,42,13,'Plan',?,TRUE,FALSE,TRUE,7,NULL,'2026-12-01 09:00:00','2026-12-01 09:00:00.123456'),
                (2,42,14,'Deleted',?,FALSE,TRUE,FALSE,8,'old',NULL,CURRENT_TIMESTAMP),
                (3,42,15,'Manual','{"name":"Manual"}',FALSE,FALSE,TRUE,4,NULL,NULL,CURRENT_TIMESTAMP),
                (4,42,16,'Off','{"autoApproveLevels":null}',TRUE,FALSE,FALSE,3,NULL,NULL,CURRENT_TIMESTAMP)
                """, PLAN, PLAN);
        // Span multiple pages with sparse ids to exercise the entire cutover, including deleted plans.
        for (int i = 1; i <= 130; i++) {
            db.update("""
                    INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled,deleted)
                    VALUES(?,42,9,'Archived',?,FALSE,TRUE)
                    """, i * 10L, PLAN);
        }
        db.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,run_id,status)
                VALUES('configuration',1,13,42,'original-run','WAITING')
                """);
        db.update("""
                INSERT INTO ai_ops_repair_authorization(id,originating_attempt_id,actor_id,agent_id,generation,state,asset_id)
                VALUES(201,301,42,'api',7,'ACTIVE',77),(204,302,42,'api',7,'PENDING',NULL)
                """);
        db.update("INSERT INTO audit_log(user_id,action,detail,result) VALUES(42,'AI_AUTO_APPROVE_POLICY','old','success')");
        for (String status : List.of("pending", "approved")) {
            db.update("""
                    INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                        final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,
                        expires_at,decided_by,dispatched_task_id)
                    VALUES(?,?,42,'operator','ai_auto','shell','echo','[]','echo',60,?,'LOW',?,
                        '2026-12-01 09:00:00','2030-12-01 09:00:00',?,?)
                    """, status, "task-" + status, "a".repeat(64), status, "pending".equals(status) ? null : 42L,
                    "pending".equals(status) ? null : "dispatched");
        }
    }
}
