package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.MonitorTriggerEngine.Payload;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorRunCompleted;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@SpringJUnitConfig
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MonitorTriggerEngineTest {
    @Configuration
    @EnableTransactionManagement
    @Import({AiOpsStore.class, MonitorTriggerEngine.class, MonitorTriggerCommands.class})
    static class Config {
        @Bean DataSource dataSource() { return new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""); }
        @Bean JdbcTemplate jdbc(DataSource data) { return new JdbcTemplate(data); }
        @Bean DataSourceTransactionManager manager(DataSource data) { return new DataSourceTransactionManager(data); }
        @Bean TransactionTemplate tx(DataSourceTransactionManager manager) { return new TransactionTemplate(manager); }
        @Bean ObjectMapper json() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired AiOpsStore store;
    @Autowired MonitorTriggerEngine engine;
    @Autowired MonitorTriggerCommands commands;
    @MockitoBean AiOpsTargets targets;
    @Autowired TransactionTemplate tx;
    @Autowired ApplicationEventPublisher events;

    @BeforeEach
    void setup() {
        when(targets.actorActive(7)).thenReturn(true);
        for (String table : List.of("monitor_delivery", "monitor_subscription_change", "monitor_subscription",
                "monitor_trigger_request", "monitor_trigger_change", "monitor_trigger",
                "monitor_probe_run", "monitor_probe", "ai_ops_plan")) {
            jdbc.update("DELETE FROM " + table);
        }
        engine.drainHints();
        probe(1);
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled,wake_version)
                VALUES(12,7,5,'owner','{}',TRUE,8),(13,9,6,'other','{}',TRUE,3)
                """);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pauseAndResumeBeforeTheSweepPreserveBothEdgesAndFenceOnlyThePausedRule(boolean fullForm) {
        trigger(1, 1, "GT", 80);
        trigger(2, 1, "GT", 80);
        subscribe(1, 1, null);
        subscribe(2, 2, null);
        long fired = sample(1, 90);
        long cleared = sample(1, 70);
        assertThat(state(fired)).isEqualTo("PENDING");
        assertThat(state(cleared)).isEqualTo("PENDING");

        toggle(fullForm, 1, false);
        assertThat(state(fired)).isEqualTo("DONE");
        assertThat(state(cleared)).isEqualTo("DONE");
        assertThat(count("""
                monitor_trigger WHERE id=1 AND enabled=FALSE AND episode=1 AND firing=FALSE
                    AND last_fired_at IS NOT NULL AND last_recovered_at IS NOT NULL AND last_run_id=?
                """, cleared)).isOne();
        assertThat(edges(1)).containsExactly("1:FIRING:" + fired, "1:RECOVERED:" + cleared);
        assertThat(edges(2)).isEqualTo(edges(1));
        assertThat(count("monitor_delivery WHERE subscription_id=1 AND edge='FIRING' AND status='SKIPPED'")).isOne();
        assertThat(count("monitor_delivery WHERE subscription_id=2 AND status='PENDING'")).isEqualTo(2);

        long duringPause = sample(1, 95);
        toggle(fullForm, 2, true);
        engine.sweep();
        assertThat(count("monitor_trigger WHERE id=1 AND enabled=TRUE AND after_run_id=? AND episode=1", duringPause)).isOne();
        assertThat(edges(2)).endsWith("2:FIRING:" + duringPause);
        long fresh = sample(1, 92);
        engine.sweep();
        assertThat(edges(1)).containsExactly("1:FIRING:" + fired, "1:RECOVERED:" + cleared, "2:FIRING:" + fresh);
    }

    private void toggle(boolean fullForm, long version, boolean enabled) {
        if (fullForm) {
            commands.update(7, 1, new MonitorTriggerCommands.Input("toggle-" + version, 4, version, "response",
                    "response_ms", "GT", 80, 1, null, 1, enabled, List.of(), List.of("inapp"), null));
        } else {
            commands.enabled(7, 1, version, enabled);
        }
    }

    @Test
    void latestValidWindowsShareRunsButNotIntermediateBreachesOrManualSamples() {
        jdbc.update("UPDATE monitor_probe SET interval_seconds=15");
        trigger(1, 1, "GT", 80);
        subscribe(1, 1, null);
        long window = commands.create(7, 1, new MonitorTriggerCommands.Input("minute", 4, null, "minute",
                "response_ms", "GT", 80, 1, null, 1, true, List.of(), List.of("inapp"), null, 60));
        long destination = jdbc.queryForObject("SELECT id FROM monitor_subscription WHERE trigger_id=?", Long.class, window);
        long first = scheduled(0, 95);
        long cleared = scheduled(15, 60);
        scheduled(30, 70);
        scheduled(45, null);
        engine.sweep();
        assertThat(edges(1)).containsExactly("1:FIRING:" + first, "1:RECOVERED:" + cleared);
        assertThat(edges(destination)).isEmpty();

        scheduled(60, 10);
        long selected = scheduled(75, 91);
        engine.sweep();
        assertThat(edges(destination)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT window_state_json FROM monitor_trigger WHERE id=?", String.class, window))
                .doesNotContain("body_bytes");
        jdbc.update("DELETE FROM monitor_probe_run WHERE id=?", selected);
        sample(1, 20);
        scheduled(90, null);
        long last = scheduled(105, null);
        new MonitorTriggerEngine(store, tx).sweep();
        assertThat(edges(destination)).containsExactly("1:FIRING:" + selected);
        assertThat(firstPayload(destination).evidence().value()).isEqualTo(91);
        assertThat(count("monitor_trigger WHERE id=? AND last_run_id=?", window, last)).isOne();
        scheduled(165, null);
        engine.sweep();
        assertThat(edges(destination)).hasSize(1);
        long normal = scheduled(225, 20);
        engine.sweep();
        assertThat(edges(destination)).containsExactly("1:FIRING:" + selected, "1:RECOVERED:" + normal);
    }

    @Test
    void legacyWindowCannotBlockNewSlotsAfterAdoptingANonUtcEncoding() {
        jdbc.update("UPDATE monitor_probe SET interval_seconds=15");
        trigger(1, 1, "GT", 80);
        subscribe(1, 1, null);
        jdbc.update("UPDATE monitor_trigger SET window_seconds=60,consecutive=2");
        scheduled(45, 95);
        engine.sweep();
        long wallBucket = LocalDateTime.of(2026, 1, 1, 0, 0).toEpochSecond(ZoneOffset.UTC) / 60;
        jdbc.update("UPDATE monitor_trigger SET window_state_json=?",
                "{\"bucket\":" + wallBucket + ",\"closed\":true,\"latest\":null}");
        long next = scheduled(105, 96);
        engine.sweep();
        if (StorageTime.OFFSET.equals(ZoneOffset.UTC)) {
            assertThat(edges(1)).containsExactly("1:FIRING:" + next);
        } else {
            assertThat(edges(1)).isEmpty();
            long fresh = scheduled(165, 97);
            engine.sweep();
            assertThat(edges(1)).containsExactly("1:FIRING:" + fresh);
        }
    }

    @Test
    void windowStreaksCannotCrossEmptyBucketsOrRuleFences() {
        jdbc.update("UPDATE monitor_probe SET interval_seconds=15");
        trigger(1, 1, "GT", 80);
        subscribe(1, 1, null);
        jdbc.update("UPDATE monitor_trigger SET window_seconds=60,consecutive=2");
        scheduled(0, 99);
        scheduled(15, 99);
        commands.enabled(7, 1, 1, false);
        commands.enabled(7, 1, 2, true);
        scheduled(45, null);
        scheduled(60, 99);
        scheduled(105, 99);
        scheduled(225, 99);
        engine.sweep();
        assertThat(edges(1)).isEmpty();
        long last = scheduled(285, 99);
        engine.sweep();
        assertThat(edges(1)).containsExactly("1:FIRING:" + last);
    }

    private long scheduled(int second, Integer value) {
        long id = run(1, value == null ? "UNKNOWN" : "HEALTHY", value == null ? null : reading(value));
        jdbc.update("UPDATE monitor_probe_run SET scheduled_for=?,run_intent='SCHEDULED' WHERE id=?",
                LocalDateTime.of(2026, 1, 1, 0, 0).plusSeconds(second), id);
        complete(1, id, value != null);
        return id;
    }

    @Test
    void aToggleCannotPassADeferredHeadOrCommitHalfOfAnOversizedBacklog() {
        trigger(1, 1, "GT", 80);
        subscribe(1, 1, null);
        long head = sample(1, 90);
        for (int i = 0; i < 32; i++) sample(1, 70);
        assertThatThrownBy(() -> commands.enabled(7, 1, 1, false))
                .isInstanceOf(BusinessException.class).hasMessage("MONITOR_EVALUATION_PENDING");
        assertThat(count("monitor_probe_run WHERE evaluation_state='PENDING'")).isEqualTo(33);
        assertThat(count("monitor_delivery")).isZero();
        jdbc.update("""
                UPDATE monitor_probe_run SET evaluation_state='FAILED',evaluate_after=TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP(6))
                WHERE id=?
                """, head);
        assertThatThrownBy(() -> toggle(true, 1, false))
                .isInstanceOf(BusinessException.class).hasMessage("MONITOR_EVALUATION_PENDING");
        assertThat(count("monitor_trigger WHERE enabled=TRUE AND version=1 AND after_run_id=0 AND episode=0")).isOne();
        assertThat(state(head)).isEqualTo("FAILED");
        jdbc.update("UPDATE monitor_probe_run SET evaluate_after=CURRENT_TIMESTAMP(6) WHERE id=?", head);
        engine.sweep();
        toggle(true, 1, false);
        assertThat(count("monitor_probe_run WHERE evaluation_state='DONE'")).isEqualTo(33);
        assertThat(count("monitor_trigger WHERE enabled=FALSE AND episode=1 AND firing=FALSE")).isOne();
        assertThat(edges(1)).hasSize(2);
    }

    @Test
    void stoppingCollectionPreservesCommittedWorkAndPreventsNewMarks() {
        trigger(1, 1, "GT", 80);
        subscribe(1, 1, null);
        long fired = sample(1, 91);
        long cleared = sample(1, 72);
        jdbc.update("UPDATE monitor_probe SET enabled=FALSE,version=5 WHERE id=1");
        long stopped = run(1, "HEALTHY", reading(95));
        jdbc.update("UPDATE monitor_probe_run SET probe_version=5 WHERE id=?", stopped);
        tx.executeWithoutResult(status -> events.publishEvent(new MonitorRunCompleted(1, 5, stopped, true)));
        engine.sweep();
        assertThat(state(stopped)).isNull();
        assertThat(state(fired)).isEqualTo("DONE");
        assertThat(state(cleared)).isEqualTo("DONE");
        assertThat(edges(1)).containsExactly("1:FIRING:" + fired, "1:RECOVERED:" + cleared);
        assertThat(firstPayload(1).evidence().probeVersion()).isEqualTo(4);
        assertThat(count("monitor_trigger WHERE episode=1 AND firing=FALSE AND last_run_id=?", cleared)).isOne();
    }

    @Test
    void onlyActiveConsumersMarkTheExactRunInsideTheCompletionTransaction() {
        long unused = sample(1, 91);
        assertThat(state(unused)).isNull();
        trigger(1, 1, "GT", 80);
        long inFlight = run(1, "HEALTHY", reading(90));
        jdbc.update("UPDATE monitor_trigger SET after_run_id=?", inFlight);
        complete(1, inFlight, true);
        assertThat(state(inFlight)).isNull();
        long eligible = run(1, "HEALTHY", reading(91));
        var event = new MonitorRunCompleted(1, 4, eligible, true);
        assertThatThrownBy(() -> events.publishEvent(event)).isInstanceOf(IllegalTransactionStateException.class);
        tx.executeWithoutResult(status -> {
            events.publishEvent(new MonitorRunCompleted(1, 3, eligible, true));
            assertThat(state(eligible)).isNull();
            events.publishEvent(event);
            assertThat(state(eligible)).isEqualTo("PENDING");
            assertThat(count("monitor_probe_run WHERE reading_valid=TRUE")).isOne();
            status.setRollbackOnly();
        });
        assertThat(state(eligible)).isNull();
        assertThat(count("monitor_probe_run WHERE reading_valid=TRUE")).isZero();
        complete(1, eligible, true);
        complete(1, eligible, false);
        engine.drainHints();
        complete(1, eligible, true);
        assertThat(state(eligible)).isEqualTo("DONE");
        assertThat(count("monitor_trigger WHERE firing=TRUE AND episode=1")).isOne();
    }

    @Test
    void shellRequiresTheExactCollectionOptInAndEachSubscriptionMustMatchTheTargetGeneration() {
        jdbc.update("""
                UPDATE monitor_probe SET kind='SHELL',target='worker',target_agent_id='worker',
                    target_generation=6,consume_shell_version=1
                """);
        trigger(1, 1, "GT", 80);
        subscribe(1, 1, 12L);
        subscribe(2, 1, null);
        jdbc.update("UPDATE monitor_subscription SET agent_id='worker',generation=6 WHERE id=1");
        jdbc.update("UPDATE monitor_subscription SET agent_id='worker',generation=5 WHERE id=2");
        assertThat(state(sample(1, 90))).isNull();
        jdbc.update("UPDATE monitor_probe SET consume_shell_version=2");
        long stale = run(1, "HEALTHY", reading(90));
        jdbc.update("UPDATE monitor_probe_run SET collection_revision=1 WHERE id=?", stale);
        complete(1, stale, true);
        assertThat(state(stale)).isNull();
        long current = sample(1, 90);
        engine.sweep();
        assertThat(edges(1)).containsExactly("1:FIRING:" + current);
        assertThat(edges(2)).isEmpty();
        assertThat(firstPayload(1).evidence().observationGeneration()).isEqualTo(6);
        assertThat(firstPayload(1).evidence().observationAgentId()).isEqualTo("worker");
    }

    @Test
    void aLostHintReplaysAllEdgesInOrderWithOnlyTheAuthorizedMetricAndFrozenRevisions() {
        trigger(1, 1, "GT", 80);
        trigger(2, 1, "EQ", 90);
        subscribe(10, 1, 12L);
        subscribe(11, 1, null);
        subscribe(12, 2, 12L);
        subscribe(13, 1, 13L);
        subscribe(14, 2, null);
        jdbc.update("UPDATE monitor_subscription SET authorized_metric='Response_ms' WHERE id=14");
        sample(1, 70);
        long both = sample(1, 90);
        long exactCleared = sample(1, 90.0001);
        long highCleared = sample(1, 75);
        long again = sample(1, 92);
        jdbc.update("UPDATE monitor_probe SET version=version+1");
        new MonitorTriggerEngine(store, tx).sweep();
        assertThat(count("monitor_probe_run WHERE evaluation_state='DONE'")).isEqualTo(5);
        assertThat(edges(10)).containsExactly("1:FIRING:" + both, "1:RECOVERED:" + highCleared, "2:FIRING:" + again);
        assertThat(edges(11)).isEqualTo(edges(10));
        assertThat(edges(12)).containsExactly("1:FIRING:" + both, "1:RECOVERED:" + exactCleared);
        assertThat(edges(13)).isEmpty();
        assertThat(edges(14)).isEmpty();
        assertThat(count("monitor_subscription WHERE last_episode<>0")).isZero();
        assertThat(count("monitor_delivery WHERE status='PENDING' AND binding_revision=3")).isEqualTo(8);
        jdbc.update("DELETE FROM monitor_probe_run");
        var snapshot = firstPayload(10);
        assertThat(snapshot.planVersion()).isEqualTo(5);
        assertThat(snapshot.wakeVersion()).isEqualTo(8);
        assertThat(snapshot.collectionRevision()).isEqualTo(2);
        assertThat(snapshot.evidence().probeVersion()).isEqualTo(4);
        assertThat(snapshot.evidence().value()).isEqualTo(90);
        assertThat(snapshot.evidence().metric()).isEqualTo("response_ms");
        assertThat(snapshot.evidence().runId()).isEqualTo(both);
        assertThat(snapshot.evidence().target()).isEqualTo("https://actual");
        assertThat(firstPayload(11)).isEqualTo(new Payload(snapshot.evidence(), 0, 0, 2));
    }

    @Test
    void invalidOrMissingValuesBreakBothStreaksWithoutClearingTheEpisode() {
        trigger(1, 1, "GTE", 80);
        subscribe(1, 1, null);
        jdbc.update("UPDATE monitor_trigger SET consecutive=2,recovery_threshold=70,recovery_consecutive=2");
        sample(1, 80);
        complete(1, run(1, "HEALTHY", reading(92)), false);
        sample(1, 81);
        engine.evaluate(1);
        assertThat(count("monitor_trigger WHERE firing=FALSE AND hit_count=1")).isOne();
        long fired = sample(1, 80);
        sample(1, 69);
        complete(1, run(1, "HEALTHY", "{\"response_ms\":{\"value\":\"0\",\"unit\":\"ms\"}}"), true);
        sample(1, 65);
        complete(1, run(1, "UNKNOWN", null), false);
        sample(1, 65);
        complete(1, run(1, "HEALTHY", "{}"), true);
        sample(1, 65);
        sample(1, 75);
        sample(1, 68);
        engine.sweep();
        assertThat(edges(1)).containsExactly("1:FIRING:" + fired);
        assertThat(count("monitor_trigger WHERE firing=TRUE AND clear_count=1 AND last_recovered_at IS NULL")).isOne();
        long recovered = sample(1, 68);
        engine.evaluate(1);
        assertThat(edges(1)).containsExactly("1:FIRING:" + fired, "1:RECOVERED:" + recovered);
        assertThat(count("monitor_trigger WHERE firing=FALSE AND clear_count=0 AND last_recovered_at IS NOT NULL")).isOne();
    }

    @Test
    void skippedRearmsInPlaceOnlyOnFreshBreachAndPauseCannotStrandAPendingRecovery() {
        trigger(1, 1, "GT", 80);
        jdbc.update("UPDATE monitor_trigger SET recovery_threshold=70");
        subscribe(1, 1, 12L);
        subscribe(2, 1, null);
        long first = sample(1, 95);
        engine.sweep();
        long identity = jdbc.queryForObject("SELECT id FROM monitor_delivery WHERE subscription_id=1", Long.class);
        jdbc.update("UPDATE monitor_delivery SET status='SKIPPED',error='paused',attempts=2 WHERE id=?", identity);
        jdbc.update("UPDATE monitor_delivery SET status='UNKNOWN' WHERE subscription_id=2");
        jdbc.update("UPDATE ai_ops_plan SET wake_enabled=FALSE WHERE id=12");
        sample(1, 90);
        engine.evaluate(1);
        assertThat(edges(1)).containsExactly("1:FIRING:" + first);
        long stale = sample(1, 91);
        jdbc.update("UPDATE ai_ops_plan SET wake_enabled=TRUE,wake_version=10,version=6 WHERE id=12");
        jdbc.update("UPDATE monitor_subscription SET version=3,after_run_id=? WHERE id=1", stale);
        jdbc.update("UPDATE monitor_trigger SET version=4");
        sample(1, 74);
        engine.sweep();
        assertThat(count("monitor_delivery WHERE status='SKIPPED'")).isOne();
        long fresh = sample(1, 93);
        sample(1, 94);
        engine.evaluate(1);
        assertThat(edges(1)).containsExactly("1:FIRING:" + fresh);
        assertThat(edges(2)).containsExactly("1:FIRING:" + first);
        assertThat(count("""
                monitor_delivery WHERE status='PENDING' AND attempts=0 AND error IS NULL
                    AND subscription_version=3 AND trigger_version=4 AND id=?
                """, identity)).isOne();
        assertThat(firstPayload(1).planVersion()).isEqualTo(6);
        assertThat(firstPayload(1).wakeVersion()).isEqualTo(10);
        long recovered = sample(1, 65);
        jdbc.update("UPDATE ai_ops_plan SET wake_enabled=FALSE WHERE id=12");
        jdbc.update("UPDATE monitor_subscription SET enabled=FALSE,version=4,after_run_id=? WHERE id=1", recovered);
        engine.evaluate(1);
        assertThat(edges(1)).containsExactly("1:FIRING:" + fresh, "1:RECOVERED:" + recovered);
    }

    @Test
    void aFailureAtCommitRollsBackEveryEdgeAndBlocksOnlyThatSourceUntilItsHeadRetries() {
        probe(2);
        for (int id = 1; id <= 2; id++) {
            trigger(id, id, "NE", 10);
            subscribe(id, id, null);
        }
        long head = sample(1, 20);
        long tail = sample(1, 10);
        long sibling = sample(2, 11);
        var failing = new AiOpsStore(jdbc, json) {
            @Override
            String json(Object value) {
                if (value instanceof Payload payload && payload.evidence().runId() == head) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void beforeCommit(boolean readOnly) {
                            throw new IllegalStateException("Injected commit failure");
                        }
                    });
                }
                return super.json(value);
            }
        };
        new MonitorTriggerEngine(failing, tx).sweep();
        assertThat(state(head)).isEqualTo("FAILED");
        assertThat(state(tail)).isEqualTo("PENDING");
        assertThat(count("monitor_probe_run WHERE evaluation_attempts=1 AND evaluate_after>CURRENT_TIMESTAMP(6)")).isOne();
        assertThat(edges(2)).containsExactly("1:FIRING:" + sibling);
        jdbc.update("UPDATE monitor_probe_run SET evaluate_after=TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP(6)) WHERE id=?", head);
        complete(1, head, true);
        engine.evaluate(1);
        assertThat(edges(1)).isEmpty();
        assertThat(count("monitor_trigger WHERE id=1 AND episode=0 AND last_run_id=0")).isOne();
        jdbc.update("UPDATE monitor_probe_run SET evaluate_after=CURRENT_TIMESTAMP(6) WHERE id=?", head);
        engine.sweep();
        assertThat(edges(1)).containsExactly("1:FIRING:" + head, "1:RECOVERED:" + tail);
        assertThat(count("monitor_probe_run WHERE evaluation_state='DONE'")).isEqualTo(3);
    }

    @Test
    void aCompetingSweepSkipsTheLockedSourceAndLeavesItsRunReplayable() {
        probe(2);
        trigger(1, 1, "GT", 80);
        trigger(2, 2, "GT", 80);
        long locked = sample(1, 90);
        long free = sample(2, 90);
        var independent = new TransactionTemplate(tx.getTransactionManager());
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT id FROM monitor_probe WHERE id=1 FOR UPDATE", Long.class);
            new MonitorTriggerEngine(store, independent).sweep();
            assertThat(state(locked)).isEqualTo("PENDING");
            assertThat(state(free)).isEqualTo("DONE");
        });
        engine.sweep();
        assertThat(state(locked)).isEqualTo("DONE");
        assertThat(count("monitor_trigger WHERE episode=1 AND firing=TRUE")).isEqualTo(2);
    }

    @Test
    void aStartedOlderRunBlocksLaterCompletionAndShadowNeverProducesEffects() {
        jdbc.update("UPDATE monitor_probe SET trigger_mode='SHADOW'");
        trigger(1, 1, "LT", 40);
        subscribe(1, 1, null);
        long older = run(1, "RUNNING", null);
        long younger = sample(1, 60);
        engine.evaluate(1);
        assertThat(state(younger)).isEqualTo("PENDING");
        jdbc.update("UPDATE monitor_probe_run SET status='UNHEALTHY',result_json=? WHERE id=?", reading(33), older);
        complete(1, older, true);
        engine.sweep();
        assertThat(count("monitor_trigger WHERE episode=1 AND firing=FALSE AND last_recovered_at IS NOT NULL")).isOne();
        assertThat(count("monitor_delivery")).isZero();
    }

    @Test
    void fanOutProgressSurvivesRestartWithoutReleasingOrRecountingAPartialRun() {
        for (int i = 1; i <= 65; i++) {
            trigger(i, 1, "LTE", 10);
            subscribe(i, i, null);
        }
        long first = sample(1, 10);
        long second = sample(1, 11);
        engine.evaluate(1);
        assertThat(state(first)).isEqualTo("PENDING");
        assertThat(count("monitor_delivery")).isBetween(1, 64);
        var restarted = new MonitorTriggerEngine(store, tx);
        for (int i = 0; i < 4; i++) restarted.sweep();
        assertThat(state(second)).isEqualTo("DONE");
        assertThat(count("monitor_trigger WHERE episode=1 AND firing=FALSE")).isEqualTo(65);
        assertThat(count("monitor_delivery WHERE edge='FIRING'")).isEqualTo(65);
        assertThat(count("monitor_delivery WHERE edge='RECOVERED'")).isEqualTo(65);
    }

    private void probe(long id) {
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,config_json,created_by,version,collection_revision,
                    interval_seconds,timeout_seconds) VALUES(?,'site','HTTP','https://host','{"url":"https://actual"}',7,4,2,60,5)
                """, id);
    }

    private void trigger(long id, long probe, String comparator, double threshold) {
        jdbc.update("""
                INSERT INTO monitor_trigger(id,probe_id,probe_version,collection_revision,owner_id,name,metric,unit,
                    comparator,threshold) VALUES(?,?,4,2,7,'response','response_ms','ms',?,?)
                """, id, probe, comparator, threshold);
    }

    private void subscribe(long id, long trigger, Long plan) {
        jdbc.update("""
                INSERT INTO monitor_subscription(id,trigger_id,destination,authorized_metric,binding_revision,plan_id)
                VALUES(?,?,?,'response_ms',3,?)
                """, id, trigger, plan == null ? "NOTIFY:inapp" : "PLAN:" + plan, plan);
    }

    private long run(long probe, String status, String result) {
        return store.insert("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,collection_revision,status,finished_at,result_json)
                VALUES(?,4,2,?,CURRENT_TIMESTAMP(6),?)
                """, probe, status, result);
    }

    private String reading(double value) {
        return store.json(Map.of("response_ms", new Metric("response_ms", value, "ms"),
                "body_bytes", new Metric("body_bytes", 1024d, "bytes")));
    }

    private long sample(long probe, double value) {
        long id = run(probe, "HEALTHY", reading(value));
        complete(probe, id, true);
        return id;
    }

    private void complete(long probe, long id, boolean valid) {
        tx.executeWithoutResult(status -> events.publishEvent(new MonitorRunCompleted(probe, 4, id, valid)));
    }

    private int count(String from, Object... args) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class, args);
    }

    private String state(long id) {
        return jdbc.queryForObject("SELECT evaluation_state FROM monitor_probe_run WHERE id=?", String.class, id);
    }

    private List<String> edges(long subscription) {
        return jdbc.queryForList("""
                SELECT CONCAT(episode,':',edge,':',run_id) FROM monitor_delivery WHERE subscription_id=? ORDER BY id
                """, String.class, subscription);
    }

    private Payload firstPayload(long subscription) {
        var raw = jdbc.queryForObject("""
                SELECT payload_json FROM monitor_delivery WHERE subscription_id=? ORDER BY id LIMIT 1
                """, String.class, subscription);
        assertThat(store.read(raw, JsonNode.class).size()).isEqualTo(4);
        assertThat(raw).doesNotContain("body_bytes");
        return store.read(raw, Payload.class);
    }
}
