package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScheduledScriptMigrationTest {
    private static final String PLANS = """
            SELECT id,task_type,enabled,created_by,execution_user_id,definition_version,cron_expression,time_zone,
                   next_run_at,target_type,target_ids,security_policy_json FROM ai_scheduled_task ORDER BY id
            """;
    private static final String HISTORY = """
            SELECT id,scheduled_task_id,slot_key,state,report_id,task_id,error,created_at,updated_at,scheduled_for,
                   definition_version,definition_snapshot_json,target_snapshot_json,scan_id,run_id,skip_reason
            FROM ai_schedule_occurrence ORDER BY id
            """;

    @ParameterizedTest
    @CsvSource({"migration,1.2.108,1.2.109", "finalmigration,1.2.79,1.2.80"})
    void preservesExistingIntentAndEnforcesNewClaimBoundaries(String chain, String prior, String version)
            throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:scheduled_script_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        try (var keepAlive = data.getConnection()) {
            String location = "classpath:db/" + chain;
            Flyway.configure().dataSource(data).locations(location).target(prior).load().migrate();
            var jdbc = new JdbcTemplate(data);
            seedHistory(jdbc);
            var plans = jdbc.queryForList(PLANS);
            var history = jdbc.queryForList(HISTORY);

            var upgrade = Flyway.configure().dataSource(data).locations(location).target(version).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(upgrade.info().current().getChecksum()).isEqualTo(ScheduledScriptSchema.checksum());
            upgrade.validate();
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            assertThat(FinalSchemaContract.verifyScheduledScripts(keepAlive)).isEmpty();

            var latest = Flyway.configure().dataSource(data).locations(location).load();
            var remaining = latest.migrate();
            assertThat(remaining.migrations).extracting(migration -> migration.description)
                    .startsWith("schedule calendar", "scheduled analysis model", "retire script templates");
            latest.validate();
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_scheduled_task
                    WHERE ai_provider IS NULL AND ai_model IS NULL AND reasoning_effort IS NULL
                    """, Integer.class)).isEqualTo(plans.size());
            assertThat(jdbc.queryForList("SELECT overlap_policy FROM ai_scheduled_task", String.class))
                    .containsExactly("BOTH", "BOTH", "BOTH");
            jdbc.update("UPDATE ai_scheduled_task SET overlap_policy='FIRST' WHERE id=1");
            assertThat(latest.migrate().migrationsExecuted).isZero();
            assertThat(jdbc.queryForObject("SELECT overlap_policy FROM ai_scheduled_task WHERE id=1", String.class))
                    .isEqualTo("FIRST");

            assertThat(jdbc.queryForList(PLANS)).isEqualTo(plans);
            assertThat(jdbc.queryForList(HISTORY)).isEqualTo(history);
            assertThat(jdbc.queryForObject("SELECT membership_revision FROM tag WHERE id=8", Long.class)).isOne();
            assertThatThrownBy(() -> jdbc.update("UPDATE tag SET membership_revision=0 WHERE id=8"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(jdbc.queryForObject("""
                    SELECT t.target_agent_ids FROM ai_inspect_report r JOIN task t ON t.id=r.pending_task_id
                    JOIN ai_schedule_occurrence o ON o.report_id=r.id AND o.task_id=t.id
                    JOIN ai_inspect_report_task_binding b ON b.report_id=r.id AND b.task_id=t.id
                    JOIN dispatch_confirmation c ON c.pending_task_id=t.id AND c.submitted_by=t.created_by
                    WHERE r.status='pending_confirmation' AND r.execution_task_id IS NULL AND t.status=6
                      AND c.status='pending' AND c.consumed_at IS NULL AND c.dispatched_task_id IS NULL
                      AND c.signature_version=2 AND c.intent_hmac=? AND c.provenance_json=t.provenance_json
                      AND t.source='scheduled' AND t.approval_status='pending' AND o.id='pending'
                    """, String.class, "a".repeat(64))).isEqualTo("[\"host-a\",\"host-b\"]");
            assertThat(jdbc.queryForList("SELECT id FROM ai_scheduled_task WHERE script_due_epoch IS NOT NULL"))
                    .isEmpty();
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_schedule_occurrence WHERE planned_epoch IS NULL
                        AND active_schedule_id IS NULL AND pending_task_id IS NULL AND next_check_at IS NULL
                        AND current_wave=0 AND halted=FALSE
                    """, Integer.class)).isEqualTo(history.size());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_schedule_reservation", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_schedule_wave", Integer.class)).isZero();

            assertClaimKeys(jdbc);
            assertReservationsAndWaves(jdbc);
            assertTargetCapacity(jdbc);
        }
    }

    private static void seedHistory(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO tag(id,name) VALUES(8,'group')");
        jdbc.update("""
                INSERT INTO ai_scheduled_task(id,name,task_type,enabled,created_by,execution_user_id,definition_version,
                    cron_expression,time_zone,next_run_at,target_type,target_ids,security_policy_json)
                VALUES (1,'ordinary','inspect',TRUE,7,7,3,'0 30 1 * * *','America/New_York','2026-11-01 01:30:00',
                        'agent','host-a,host-b',NULL),
                       (2,'review','custom',FALSE,7,9,4,'0 * * * * *','UTC',NULL,'cluster','5',NULL),
                       (3,'scan','SECURITY_SCAN',TRUE,8,8,6,'0 * * * * *','UTC','2026-10-01 10:11:00',
                        'agent','host-c','{"policy":1}')
                """);
        jdbc.update("""
                INSERT INTO task(id,name,status,timeout_seconds,source,approval_status,target_agent_ids,created_by,provenance_json)
                VALUES ('approval','ordinary',6,120,'scheduled','pending','["host-a","host-b"]',7,'{"schedule":1}')
                """);
        jdbc.update("INSERT INTO task_target_snapshot VALUES ('approval',2,0)");
        jdbc.update("INSERT INTO task_target_snapshot_item VALUES ('approval','host-a',2),('approval','host-b',3)");
        jdbc.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id='approval'");
        jdbc.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,
                    expires_at,signature_version,provenance_json)
                VALUES ('confirmation','approval',7,'creator','scheduled','shell','date','["host-a","host-b"]',
                    'date',120,?,'HIGH','pending','2026-10-01 10:00:00','2026-10-01 10:15:00',2,'{"schedule":1}')
                """, "a".repeat(64));
        jdbc.update("""
                INSERT INTO ai_inspect_report(id,scheduled_task_id,pending_task_id,status)
                VALUES (41,1,'approval','pending_confirmation')
                """);
        jdbc.update("INSERT INTO ai_inspect_report_task_binding(report_id,task_id) VALUES (41,'approval')");
        jdbc.update("""
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,report_id,task_id,error)
                VALUES ('pending',1,'slot:123:America/New_York','SENT',41,'approval',NULL),
                       ('manual',1,'manual:request','UNKNOWN',42,'dispatched','receipt missing'),
                       ('queued',2,'slot:456:UTC','CLAIMED',NULL,NULL,NULL)
                """);
        for (String state : List.of("WAITING", "WAITING_EXPIRED", "PARTIAL", "COMPLETED", "FAILED",
                "CANCELLED", "SKIPPED", "SKIPPED_OVERLAP")) {
            jdbc.update("""
                    INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,scheduled_for,
                        definition_version,definition_snapshot_json,target_snapshot_json,scan_id,run_id,skip_reason)
                    VALUES (?,3,?,?,'2026-10-01 10:10:00.123456',6,'{"policy":1}','["host-c"]',71,'scan-run',?)
                    """, state, "security:" + state, state, state.startsWith("SKIPPED") ? "overlap" : null);
        }
    }

    private static void assertClaimKeys(JdbcTemplate jdbc) {
        String claim = """
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,planned_epoch,
                    active_schedule_id,pending_task_id,next_check_at)
                VALUES (?,?,?,'WAITING',2200000000,?,?,CURRENT_TIMESTAMP(6))
                """;
        jdbc.update(claim, "first", 1, "cron:2200000000", 1, "approval-1");
        assertThatThrownBy(() -> jdbc.update(claim, "overlap", 1, "manual:new", 1, "approval-2"))
                .isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(claim, "alias", 2, "cron:2200000000", 2, "approval-1"))
                .isInstanceOf(DuplicateKeyException.class);
        jdbc.update(claim, "independent", 2, "cron:2200000000", 2, "approval-2");
        jdbc.update("""
                UPDATE ai_schedule_occurrence SET state='CANCELLED',active_schedule_id=NULL,next_check_at=NULL
                WHERE id='first'
                """);
        assertThatThrownBy(() -> jdbc.update(claim, "replay", 1, "cron:2200000000", 1, "approval-3"))
                .isInstanceOf(DuplicateKeyException.class);
        jdbc.update(claim, "next", 1, "manual:new", 1, "approval-3");
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_schedule_occurrence SET state='INVALID' WHERE id='next'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static void assertReservationsAndWaves(JdbcTemplate jdbc) {
        jdbc.update("""
                INSERT INTO ai_schedule_reservation(resource_key,occurrence_id)
                VALUES ('host:a','next'),('group:5','next')
                """);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_schedule_reservation VALUES ('host:a','independent')"))
                .isInstanceOf(DuplicateKeyException.class);
        jdbc.update("""
                INSERT INTO ai_schedule_wave(job_id,occurrence_id,task_id,wave_no,released,deadline)
                VALUES ('canary','next','execution',0,TRUE,'2026-10-01 10:10:00.123456'),
                       ('held-a','next','execution',1,FALSE,NULL),('held-b','next','execution',1,FALSE,NULL)
                """);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO ai_schedule_wave(job_id,occurrence_id,task_id,wave_no,released)
                VALUES ('canary','independent','other',0,TRUE)
                """)).isInstanceOf(DuplicateKeyException.class);
    }

    private static void assertTargetCapacity(JdbcTemplate jdbc) {
        String selectors = "x".repeat(4096);
        jdbc.update("UPDATE ai_scheduled_task SET target_ids=?,script_due_epoch=2200000000 WHERE id=1", selectors);
        assertThat(jdbc.queryForObject("SELECT target_ids FROM ai_scheduled_task WHERE script_due_epoch=2200000000",
                String.class)).isEqualTo(selectors);
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_scheduled_task SET target_ids=NULL WHERE id=1"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_scheduled_task SET target_ids=? WHERE id=1", selectors + "x"))
                .isInstanceOf(DataIntegrityViolationException.class);
        // Fifty 64-character identities can be much longer after JSON escaping.
        String targets = IntStream.range(10, 60).mapToObj(i -> "\"" + "\\u001f".repeat(62) + i + "\"")
                .collect(Collectors.joining(",", "[", "]"));
        jdbc.update("INSERT INTO task(id,name,status,timeout_seconds,target_agent_ids) VALUES ('long','batch',6,120,?)",
                targets);
        assertThat(jdbc.queryForObject("SELECT target_agent_ids FROM task WHERE id='long'", String.class))
                .isEqualTo(targets);
    }
}
