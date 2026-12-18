package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MonitorTriggerMigrationTest {
    private static final String LEGACY_INCIDENT = """
            INSERT INTO ai_ops_incident(plan_id, probe_id, probe_version, binding_version, actor_id, target,
                status, session_id, trigger_json, latest_json, trend_json, started_at, updated_at)
            VALUES(19, 21, 9, 3, 7, 'https://example.test', 'FIRING', ?, '{}', '{"status_code":503}', '[]',
                CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
            """;

    @ParameterizedTest
    @CsvSource({"migration, 1.2.105, 1.2.106", "finalmigration, 1.2.76, 1.2.77"})
    void upgradesWithoutAdoptingLegacyConsumersAndFencesNewBindings(String chain, String prior, String current)
            throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:monitor_triggers_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        String location = "classpath:db/" + chain;
        try (var keepAlive = source.getConnection()) {
            Flyway.configure().dataSource(source).locations(location).target(prior).load().migrate();
            var jdbc = new JdbcTemplate(source);
            seedLegacyConsumers(jdbc);

            var upgrade = Flyway.configure().dataSource(source).locations(location).target(current).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            upgrade.validate();
            assertThat(upgrade.info().current().getChecksum()).isEqualTo(MonitorTriggerSchema.checksum());
            assertThat(upgrade.migrate().migrationsExecuted).isZero();

            assertLegacyConsumers(jdbc);
            assertTriggerAndSubscriptionIdentity(jdbc);
            assertEpisodeIdentity(jdbc);
        }
    }

    private static void seedLegacyConsumers(JdbcTemplate jdbc) {
        jdbc.update("""
                INSERT INTO monitor_probe(id, name, kind, target, interval_seconds, timeout_seconds, created_by,
                    version, alert_json, alert_state, managed, target_agent_id, target_generation)
                VALUES(21, 'external', 'HTTP', 'https://example.test', 60, 10, 7, 9,
                       '{"threshold":400}', 'FIRING', FALSE, NULL, NULL),
                      (22, 'collector', 'SHELL', 'host', 60, 10, 7, 4, NULL, NULL, TRUE, 'host', 8)
                """);
        jdbc.update("""
                INSERT INTO monitor_probe_run(id, probe_id, probe_version, status, trusted, finished_at)
                VALUES(51, 21, 9, 'UNHEALTHY', TRUE, CURRENT_TIMESTAMP), (52, 22, 4, 'RUNNING', FALSE, NULL)
                """);
        jdbc.update("""
                INSERT INTO monitor_metric_point(probe_id, run_id, metric_key, value_double)
                VALUES(21, 51, 'status_code', 503)
                """);
        jdbc.update("INSERT INTO ai_ops_plan(id, actor_id, version, name, definition_json, enabled) "
                + "VALUES(19, 7, 2, 'disabled', '{}', FALSE)");
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id, probe_id, link_version, linked) VALUES(19, 21, 3, TRUE)");
        jdbc.update("""
                INSERT INTO ai_ops_rule(id, plan_id, version, probe_revision, definition_json, enabled, locked)
                VALUES(6, 19, 5, 4, '{}', TRUE, TRUE)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_rule_instance(rule_id, plan_id, agent_id, generation, probe_id, rule_version, status)
                VALUES(6, 19, 'host', 8, 22, 5, 'ACTIVE')
                """);
        jdbc.update("""
                INSERT INTO ai_ops_collector_consent(rule_id, plan_id, plan_version, pending_task_id, rule_fingerprint,
                    probes_json) VALUES(6, 19, 2, 'approval', 'original', '[22]')
                """);
        jdbc.update(LEGACY_INCIDENT, "legacy");
        jdbc.update("""
                INSERT INTO ai_ops_signal_state(plan_id, probe_id, plan_version, binding_version, probe_version,
                    last_run_id, incident_id) VALUES(19, 21, 2, 3, 9, 51, 1)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id, plan_id, plan_version, incident_id, actor_id, status)
                VALUES('legacy', 19, 2, 1, 7, 'PENDING')
                """);
    }

    private static void assertLegacyConsumers(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForList("""
                SELECT id FROM monitor_probe WHERE trigger_mode='LEGACY' AND trigger_cutover_run_id=0
                    AND collection_revision=1 AND consume_shell_version IS NULL ORDER BY id
                """, Long.class)).containsExactly(21L, 22L);
        assertThat(jdbc.queryForList("""
                SELECT status FROM monitor_probe_run WHERE collection_revision=1 AND evaluation_state IS NULL
                    AND evaluate_after IS NULL AND evaluation_attempts=0 AND reading_valid=FALSE ORDER BY id
                """, String.class)).containsExactly("UNHEALTHY", "RUNNING");
        assertThat(jdbc.queryForObject("""
                SELECT p.alert_json FROM monitor_probe p
                JOIN monitor_probe_run r ON r.probe_id=p.id AND r.probe_version=p.version
                JOIN monitor_metric_point m ON m.run_id=r.id
                WHERE p.id=21 AND p.alert_state='FIRING' AND r.trusted=TRUE AND m.value_double=503
                """, String.class)).isEqualTo("{\"threshold\":400}");
        assertThat(jdbc.queryForObject("""
                SELECT i.latest_json FROM ai_ops_incident i
                JOIN ai_ops_start a ON a.incident_id=i.id AND a.session_id=i.session_id
                JOIN ai_ops_signal_state s ON s.incident_id=i.id AND s.plan_id=i.plan_id AND s.probe_id=i.probe_id
                JOIN ai_ops_network_probe n ON n.plan_id=s.plan_id AND n.probe_id=s.probe_id
                JOIN ai_ops_plan p ON p.id=n.plan_id AND p.version=s.plan_version
                WHERE p.enabled=FALSE AND p.wake_enabled=TRUE AND p.wake_version=1 AND n.linked=TRUE
                    AND s.after_run_id=0 AND s.last_run_id=51 AND s.binding_version=n.link_version
                    AND i.status='FIRING' AND i.subscription_id IS NULL AND i.subscription_version IS NULL
                    AND i.binding_revision IS NULL AND i.trigger_id IS NULL AND i.trigger_version IS NULL
                    AND i.trigger_episode IS NULL AND i.wake_version IS NULL
                """, String.class)).isEqualTo("{\"status_code\":503}");
        assertThat(jdbc.queryForObject("""
                SELECT c.probes_json FROM ai_ops_collector_consent c
                JOIN ai_ops_rule r ON r.id=c.rule_id AND r.plan_id=c.plan_id
                JOIN ai_ops_rule_instance i ON i.rule_id=r.id AND i.rule_version=r.version
                JOIN monitor_probe p ON p.id=i.probe_id AND p.target_generation=i.generation
                WHERE p.managed=TRUE AND r.locked=TRUE AND c.completed=FALSE
                    AND c.pending_task_id='approval' AND c.rule_fingerprint='original'
                """, String.class)).isEqualTo("[22]");
        for (String table : new String[]{"monitor_trigger", "monitor_subscription", "monitor_delivery"}) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)).as(table).isZero();
        }
        jdbc.update(LEGACY_INCIDENT, "still-legacy");
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO ai_ops_rule_instance(rule_id, plan_id, agent_id, generation, probe_id, rule_version, status)
                VALUES(7, 19, 'host', 8, 22, 1, 'ACTIVE')
                """)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO ai_ops_start(session_id, plan_id, plan_version, incident_id, actor_id, status)
                VALUES('duplicate', 19, 2, 1, 7, 'PENDING')
                """)).isInstanceOf(DuplicateKeyException.class);
    }

    private static void assertTriggerAndSubscriptionIdentity(JdbcTemplate jdbc) {
        jdbc.update("""
                INSERT INTO monitor_trigger(probe_id, probe_version, owner_id, name, metric, comparator, threshold)
                VALUES(21, 9, 7, 'same', 'status_code', '>=', 400), (21, 9, 7, 'same', 'status_code', '=', 503)
                """);
        assertThat(jdbc.queryForList("""
                SELECT id FROM monitor_trigger WHERE collection_revision=1 AND version=1 AND enabled=TRUE
                    AND retired=FALSE AND after_run_id=0 AND last_run_id=0 AND hit_count=0 AND clear_count=0
                    AND firing=FALSE AND episode=0 AND last_fired_at IS NULL AND last_recovered_at IS NULL ORDER BY id
                """, Long.class)).containsExactly(1L, 2L);
        String request = "INSERT INTO monitor_trigger_request(actor_id, request_key, fingerprint, trigger_id) "
                + "VALUES(?, 'key', 'fingerprint', ?)";
        jdbc.update(request, 7, 1);
        jdbc.update(request, 8, 2);
        assertThatThrownBy(() -> jdbc.update(request, 7, 2)).isInstanceOf(DuplicateKeyException.class);

        jdbc.update("""
                INSERT INTO monitor_subscription(trigger_id, destination, authorized_metric, plan_id)
                VALUES(1, 'PLAN:19', 'status_code', 19), (2, 'PLAN:19', 'status_code', 19),
                      (1, 'NOTIFY:inapp', 'status_code', NULL)
                """);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM monitor_subscription WHERE scope_key='SOURCE' AND binding_revision=1
                    AND version=1 AND enabled=TRUE AND retired=FALSE AND after_run_id=0 AND last_episode=0
                    AND incident_id IS NULL
                """, Long.class)).isEqualTo(3);
        String scoped = """
                INSERT INTO monitor_subscription(trigger_id, destination, scope_key, authorized_metric, plan_id)
                VALUES(1, 'PLAN:19', ?, 'status_code', 19)
                """;
        jdbc.update(scoped, "host:8");
        assertThatThrownBy(() -> jdbc.update(scoped, "SOURCE")).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO monitor_subscription(trigger_id, destination, authorized_metric)
                VALUES(2, 'NOTIFY:inapp', NULL)
                """)).isInstanceOf(DataIntegrityViolationException.class);
    }

    private static void assertEpisodeIdentity(JdbcTemplate jdbc) {
        String incident = """
                INSERT INTO ai_ops_incident(plan_id, probe_id, probe_version, binding_version, actor_id, target,
                    status, session_id, trigger_json, latest_json, trend_json, started_at, updated_at,
                    subscription_id, subscription_version, binding_revision, trigger_id, trigger_version,
                    trigger_episode, wake_version)
                VALUES(19, 21, 9, 3, 7, 'https://example.test', 'FIRING', ?, '{}', '{}', '[]',
                    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, ?, ?, ?, ?, 1, ?, 1)
                """;
        jdbc.update(incident, "first", 1, 1, 1, 1, 1);
        assertThatThrownBy(() -> jdbc.update(incident, "resumed", 1, 3, 1, 1, 1))
                .isInstanceOf(DuplicateKeyException.class);
        jdbc.update(incident, "second-trigger", 2, 1, 1, 2, 1);
        jdbc.update(incident, "next-episode", 1, 3, 1, 1, 2);
        jdbc.update(incident, "rebound", 1, 4, 2, 1, 2);

        String delivery = """
                INSERT INTO monitor_delivery(subscription_id, subscription_version, binding_revision,
                    trigger_version, episode, run_id, edge, payload_json) VALUES(3, ?, ?, 1, 1, 51, ?, '{}')
                """;
        jdbc.update(delivery, 1, 1, "FIRING");
        assertThatThrownBy(() -> jdbc.update(delivery, 3, 1, "FIRING")).isInstanceOf(DuplicateKeyException.class);
        jdbc.update(delivery, 3, 1, "RECOVERED");
        jdbc.update(delivery, 4, 2, "FIRING");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM monitor_delivery WHERE attempts=0 AND status='PENDING'
                    AND available_at IS NOT NULL AND error IS NULL
                """, Long.class)).isEqualTo(3);
        assertThatThrownBy(() -> jdbc.update(delivery, 4, 2, "OTHER"))
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("ck_monitor_delivery_edge");
    }
}
