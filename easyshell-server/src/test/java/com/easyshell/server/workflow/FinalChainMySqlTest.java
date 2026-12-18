package com.easyshell.server.workflow;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.config.DatabaseClockContract;
import com.zaxxer.hikari.HikariDataSource;
import db.support.ChatRequestEvidenceAssertions;
import db.support.FinalSchemaContract;
import db.support.SendEvidenceAssertions;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.DriverManager;
import java.sql.ResultSet;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in empty-schema rehearsal of the final production chain; never point at a real deployment. */
class FinalChainMySqlTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "EASYSHELL_FINAL_PROOF_URL", matches = "(?s).+")
    void finalChainMigratesFromReleasedBaselineAndRepeatsAsNoop() throws Exception {
        String url = System.getenv("EASYSHELL_FINAL_PROOF_URL");
        String user = System.getenv("EASYSHELL_FINAL_PROOF_USER");
        String password = System.getenv("EASYSHELL_FINAL_PROOF_PASSWORD");
        assertThat(user).isNotBlank();
        try (var pool = new HikariDataSource()) {
            pool.setJdbcUrl(url);
            pool.setUsername(user);
            pool.setPassword(password);
            pool.setMaximumPoolSize(4);
            var clock = new DatabaseClockContract();
            clock.postProcessBeforeInitialization(pool, "dataSource");
            var flyway = Flyway.configure().dataSource(pool).callbacks(clock)
                    .locations("classpath:db/finalmigration")
                    .baselineVersion("1.1.2").baselineOnMigrate(true)
                    .cleanDisabled(true).validateOnMigrate(true).load();
            assertThat(flyway.migrate().migrationsExecuted).isPositive();
            pool.getHikariPoolMXBean().softEvictConnections();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(flyway.info().pending()).as("final migration chain must be fully applied").isEmpty();
            assertThat(flyway.info().current()).isNotNull();
            try (var connection = pool.getConnection();
                 var statement = connection.createStatement();
                 var row = statement.executeQuery("SELECT storage_offset, @@session.time_zone FROM storage_clock WHERE id=1")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo(StorageTime.sqlOffset());
                assertThat(row.getString(2)).isEqualTo(StorageTime.sqlOffset());
            }
        }
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            assertThat(FinalSchemaContract.verifyCurrent(connection)).isEmpty();
            ChatRequestEvidenceAssertions.verifyGuardReplay(connection);
            connection.setAutoCommit(false);
            try {
                var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                ChatRequestEvidenceAssertions.verify(db);
                SendEvidenceAssertions.seedHistoricalResult(db);
                SendEvidenceAssertions.verify(db);
            } finally {
                connection.rollback();
                connection.setAutoCommit(true);
            }
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_schedule_occurrence'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_source_context'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_turn'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_run_attempt'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_scan' AND column_name='ai_turn_id'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name IN ('monitor_probe','monitor_probe_run','monitor_metric_point')")).isEqualTo(3);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_session_todo'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_run_stats'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_queued_message'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_provider_connection'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_provider_model'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name LIKE 'ai_team%'")).isZero();
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_work_state' AND column_name='last_viewed_message_id'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_queued_message' AND column_name='delivery' "
                    + "AND is_nullable='NO' AND column_default IS NOT NULL")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name IN ('host_security_scan','host_security_scan_target','host_security_finding',"
                    + "'host_security_observation','host_security_state_event')")).isEqualTo(5);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_finding' AND column_name IN "
                    + "('fingerprint','version','first_seen_at','last_seen_at','accepted_until','created_by')")).isEqualTo(6);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name IN ('job','job_send_attempt') AND column_name='result_payload' "
                    + "AND data_type='mediumtext' AND is_nullable='YES'")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_finding' AND index_name='uk_hs_finding_generation_fingerprint' "
                    + "AND non_unique=0")).isEqualTo(3);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name IN ('host_security_script_version','host_security_script_attempt')")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_script_attempt' AND column_name IN "
                    + "('finding_revision','script_sha256','confirmation_id','execution_state','result_code',"
                    + "'apply_state','idempotency_key')")).isEqualTo(7);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_script_version' AND index_name='uk_hs_script_version_number' "
                    + "AND non_unique=0")).isEqualTo(3);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_script_attempt' AND index_name='uk_hs_script_attempt_idempotency' "
                    + "AND non_unique=0")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_scheduled_task' AND column_name IN "
                    + "('security_policy_json','definition_version')")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_schedule_occurrence' AND column_name IN "
                    + "('scheduled_for','definition_version','definition_snapshot_json','target_snapshot_json',"
                    + "'scan_id','run_id','skip_reason')")).isEqualTo(7);
            assertThat(count(statement, """
                    SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND (
                        (table_name='ai_scheduled_task' AND column_name='target_ids' AND data_type='varchar'
                            AND character_maximum_length=4096 AND is_nullable='NO')
                        OR (table_name='task' AND column_name='target_agent_ids' AND data_type='text'
                            AND is_nullable='YES'))
                    """)).isEqualTo(2);
            assertThat(count(statement, """
                    SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                        AND data_type='bigint' AND is_nullable='YES' AND column_default IS NULL AND (
                            (table_name='ai_scheduled_task' AND column_name='script_due_epoch')
                            OR (table_name='ai_schedule_occurrence' AND column_name IN ('planned_epoch','active_schedule_id')))
                    """)).isEqualTo(3);
            assertThat(count(statement, """
                    SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                        AND data_type='timestamp' AND datetime_precision=6 AND is_nullable='YES' AND column_default IS NULL
                        AND ((table_name='ai_schedule_occurrence' AND column_name='next_check_at')
                            OR (table_name='ai_schedule_wave' AND column_name='deadline'))
                    """)).isEqualTo(2);
            assertThat(count(statement, """
                    SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                        AND table_name='ai_schedule_occurrence' AND column_name IN ('current_wave','halted')
                        AND is_nullable='NO' AND column_default='0'
                    """)).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_scan' AND column_name='occurrence_id' "
                    + "AND data_type='varchar' AND character_maximum_length=64")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_scan' AND index_name='uk_hs_scan_active_schedule' "
                    + "AND non_unique=0")).isGreaterThanOrEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_notification'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_notification' AND column_name IN "
                    + "('event_id','scan_id','finding_id','severity','event_type','channel','dedupe_key',"
                    + "'status','attempt','created_at','sent_at','last_error')")).isEqualTo(12);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_notification' AND index_name='uk_hs_notification_dedupe' "
                    + "AND non_unique=0")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_report'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_report' AND column_name IN "
                    + "('scan_id','report_version','snapshot_json','snapshot_sha256','status','file_key',"
                    + "'pdf_sha256','mime','size_bytes','renderer_version','created_at','generated_at',"
                    + "'last_error')")).isEqualTo(13);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_report' AND index_name='uk_hs_report_version' "
                    + "AND non_unique=0")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_report' AND column_name='snapshot_json' "
                    + "AND data_type='mediumtext' AND is_nullable='NO'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_report' AND column_name='file_key' "
                    + "AND data_type='varchar' AND character_maximum_length=191")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_subagent_notification'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_compaction'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name IN ('agent_bootstrap_session','agent_config_override')")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_credential' AND column_name='bootstrap_session_id'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='agent_bootstrap_session' AND column_name IN "
                    + "('token_hash','agent_id','mode','operation','generation','server_url','status','initiated_by',"
                    + "'secret_encrypted','expires_at','consumed_at','completed_at')")).isEqualTo(12);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='host_action'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_action' AND column_name IN "
                    + "('id','agent_id','generation','action','status','requested_by','reason',"
                    + "'created_at','sent_at','completed_at','error')")).isEqualTo(11);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name IN ('cluster_custom_field','cluster_agent_field')")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='cluster_custom_field' AND column_name IN "
                    + "('id','cluster_id','label','field_type','options_json','required','sort_order','created_at')")).isEqualTo(8);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='cluster_agent_field' AND column_name IN "
                    + "('cluster_id','agent_id','field_id','value_json','updated_at')")).isEqualTo(5);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_subagent_notification' AND index_name='uk_subagent_notif_child_run' "
                    + "AND non_unique=0")).isEqualTo(1);
        }
    }

    private static int count(java.sql.Statement statement, String sql) throws Exception {
        try (ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getInt(1);
        }
    }
}
