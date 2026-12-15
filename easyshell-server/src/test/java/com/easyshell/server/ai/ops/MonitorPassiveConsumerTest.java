package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.ops.AiOpsModels.Evidence;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorPassiveSampler;
import com.easyshell.server.monitor.service.MonitorPassiveScope;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Exercise the real sampler, asynchronous replay, durable edges and admission without scheduler timing. */
@SpringJUnitConfig
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MonitorPassiveConsumerTest {
    @Configuration
    @EnableTransactionManagement
    @Import({AiOpsStore.class, AiOpsIncidentContext.class, MonitorPassiveSources.class, MonitorTriggerCommands.class,
            MonitorTriggerEngine.class, MonitorTriggerDelivery.class, MonitorProjectionQueries.class, MonitorProjection.class})
    @ComponentScan(basePackageClasses = MonitorPassiveSampler.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = ".*[.](MonitorProbeHistory|MonitorPassiveSampler)"))
    static class Config {
        @Bean DataSource dataSource() { return new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""); }
        @Bean JdbcTemplate jdbc(DataSource data) { return new JdbcTemplate(data); }
        @Bean DataSourceTransactionManager manager(DataSource data) { return new DataSourceTransactionManager(data); }
        @Bean TransactionTemplate tx(DataSourceTransactionManager manager) { return new TransactionTemplate(manager); }
        @Bean ObjectMapper mapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @Autowired AiOpsStore store;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired MonitorPassiveSources sources;
    @Autowired MonitorPassiveSampler sampler;
    @Autowired MonitorTriggerEngine engine;
    @Autowired MonitorTriggerCommands commands;
    @Autowired MonitorTriggerDelivery delivery;
    @Autowired AiOpsIncidentContext context;
    @Autowired MonitorProjection projection;
    @MockitoBean AiOpsTargets targets;
    @MockitoBean ChatNotificationService notifications;
    @MockitoBean ChannelMessageRouter channels;
    private int sequence;

    @BeforeEach
    void setup() {
        engine.drainHints();
        for (String table : List.of("ai_ops_start", "ai_ops_incident", "monitor_delivery", "monitor_subscription_change",
                "monitor_subscription", "monitor_trigger_change", "monitor_trigger_request", "monitor_trigger",
                "monitor_metric_point", "monitor_probe_trend", "monitor_probe_run", "monitor_passive_slot", "monitor_probe",
                "ai_ops_plan", "cluster_agent", "cluster", "host_identity", "agent", "sys_user")) {
            jdbc.update("DELETE FROM " + table);
        }
        when(targets.actorActive(71)).thenReturn(true);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(71,'operator','unused','USER',1)");
        jdbc.update("INSERT INTO cluster(id,name,created_by) VALUES(12,'fleet',71)");
        for (String id : List.of("a", "b")) {
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,'node','192.0.2.4',1)", id);
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,3,1)", id);
            jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(12,?,CURRENT_TIMESTAMP(6))", id);
        }
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                VALUES(17,71,1,'check fleet',?,TRUE)
                """, plan("cluster", "12"));
    }

    @Test
    void distinctPerMemberStreaksSurviveRestartAndPartialWindowsCannotProveRecovery() {
        long probe = cluster("ANY");
        long trigger = rule(probe, "GT", 80, 2, 70d, 2);
        sample(95, 20);
        sample(20, 92);
        engine.sweep();
        assertThat(count("monitor_delivery")).isZero();
        sample(20, null);
        sample(20, 93);
        engine.sweep();
        assertThat(count("monitor_trigger WHERE firing=FALSE AND hit_count=1")).isOne();

        // Simulate a duplicate measurement carrying a newer receipt time in another run.
        sequence--;
        sample(20, 94);
        engine.sweep();
        assertThat(count("monitor_trigger WHERE hit_count=0")).isOne();
        sample(20, 96);
        engine.sweep();
        assertThat(count("monitor_delivery")).isZero();
        sample(null, 97);
        new MonitorTriggerEngine(store, tx).sweep();
        assertThat(count("monitor_delivery WHERE edge='FIRING'")).isOne();
        jdbc.update("DELETE FROM monitor_metric_point");
        jdbc.update("DELETE FROM monitor_probe_run");
        delivery.sweep();
        var incident = latest(trigger);
        assertThat(incident.agentId()).isNull();
        assertThat(incident.observationAgentId()).isNull();
        assertThat(incident.trigger().value()).isEqualTo(97);
        var proof = incident.trigger().passive();
        assertThat(proof.aggregation()).isEqualTo("ANY");
        assertThat(proof.clusterId()).isEqualTo(12L);
        assertThat(proof.scope()).isEqualTo(MonitorPassiveScope.current(jdbc, 12));
        assertThat(proof.covered()).isOne();
        assertThat(proof.expected()).isEqualTo(2);
        assertThat(proof.members()).singleElement().satisfies(member -> {
            assertThat(member.agentId()).isEqualTo("b");
            assertThat(member.generation()).isEqualTo(3L);
            assertThat(member.sampleId()).isEqualTo("reading:" + sequence + ":b");
            assertThat(member.sampledAt()).isNotNull();
        });
        assertThat(context.canStart(store.plan(17, false), incident)).isTrue();
        assertThat(context.resolveRepairScope(new AiOpsRepairScope.Binding(71, incident.sessionId(), 17,
                incident.id(), "b", 3), true)).isEmpty();
        sample(20, 20);
        sample(20, null);
        sample(null, null);
        sample(20, 20);
        sample(20, 75);
        sample(20, 20);
        engine.sweep();
        delivery.sweep();
        assertThat(count("monitor_trigger WHERE firing=TRUE AND clear_count=1")).isOne();
        assertThat(count("monitor_delivery WHERE edge='RECOVERED'")).isZero();
        sample(20, 70);
        engine.sweep();
        delivery.sweep();
        var recovered = latest(trigger);
        assertThat(recovered.id()).isEqualTo(incident.id());
        assertThat(recovered.status()).isEqualTo("RECOVERED");
        assertThat(recovered.trigger()).isEqualTo(incident.trigger());
        assertThat(recovered.recovery().passive().members()).hasSize(2);
        assertThat(count("ai_ops_start")).isOne();
        assertThat(count("task") + count("job")).isZero();
    }

    @Test
    void anyUsesAMatchingMemberForLowerAndExactComparatorsAndAverageNeedsEveryMember() {
        long any = cluster("ANY");
        long average = cluster("AVERAGE");
        long cold = rule(any, "LT", 15, 1, 25d, 1);
        long exact = rule(any, "EQ", 10, 1, null, 1);
        long mean = rule(average, "GT", 50, 1, null, 1);
        sample(10, 92);
        engine.sweep();
        delivery.sweep();
        for (long trigger : List.of(cold, exact)) {
            Evidence fired = latest(trigger).trigger();
            assertThat(fired.value()).isEqualTo(10);
            assertThat(fired.passive().covered()).isEqualTo(2);
            assertThat(fired.passive().members()).extracting(Evidence.Member::agentId).containsExactly("a");
        }
        assertThat(latest(mean).trigger().value()).isEqualTo(51);
        assertThat(latest(mean).trigger().passive().members()).hasSize(2);
        assertThat(count("ai_ops_start")).isEqualTo(3);
        var lastFullWindow = jdbc.queryForObject("SELECT sample_at FROM monitor_probe WHERE id=?",
                LocalDateTime.class, average);
        assertThat(lastFullWindow).isNotNull();
        sample(20, null);
        engine.sweep();
        delivery.sweep();
        assertThat(count("ai_ops_incident WHERE status='FIRING'")).isEqualTo(3);
        var page = projection.plan(71, 17);
        assertThat(page.items()).hasSize(2).allSatisfy(row -> {
            assertThat(row.expected()).isEqualTo(2);
            assertThat(row.covered()).isOne();
            if (row.probe().id() == average) assertThat(row.sampleAt()).isEqualTo(lastFullWindow);
            assertThat(row.canRun() || row.trusted() || row.canEdit()).isFalse();
            assertThat(row.rules()).allMatch(MonitorViews.RuleView::eligible);
        });
        assertThat(store.json(page)).doesNotContain("reading:", "member_state_json", "sampleId");
        sample(20, 60);
        engine.sweep();
        delivery.sweep();
        assertThat(latest(cold).status()).isEqualTo("FIRING");
        assertThat(latest(exact).status()).isEqualTo("RECOVERED");
        assertThat(latest(mean).recovery().value()).isEqualTo(40);
        sample(25, 60);
        engine.sweep();
        delivery.sweep();
        assertThat(latest(cold).recovery().value()).isEqualTo(25);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 10, 50})
    void sharedClusterInvestigationsUseOneWindowAndKeepOnlyTheOutlier(int size) {
        if (size == 1) jdbc.update("DELETE FROM cluster_agent WHERE agent_id='b'");
        for (int i = 2; i < size; i++) {
            String id = "extra-" + i;
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,'node','192.0.2.4',1)", id);
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,3,1)", id);
            jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(12,?,CURRENT_TIMESTAMP(6))", id);
        }
        secondPlan();
        long any = cluster("ANY");
        long average = cluster("AVERAGE");
        long trigger = commands.create(71, any, new MonitorTriggerCommands.Input("shared", 0, null, "hot",
                "cpu_percent", "GT", 90, 1, null, 1, true, List.of(17L, 18L), List.of(), null));
        rule(average, "GT", 90, 1, null, 1);
        jdbc.update("""
                UPDATE agent SET metric_generation=3,metric_sample_id=CONCAT('reading:',id),
                    metric_sampled_at=CURRENT_TIMESTAMP(6),metric_received_at=CURRENT_TIMESTAMP(6),cpu_usage=20
                WHERE id LIKE 'extra-%'
                """);
        sample(95, 20);
        engine.sweep();
        delivery.sweep();
        assertThat(count("monitor_probe_run")).isEqualTo(2);
        assertThat(count("monitor_metric_point")).isEqualTo(2);
        assertThat(count("task") + count("job")).isZero();
        assertThat(count("ai_ops_start")).isEqualTo(size == 1 ? 3 : 2);
        var proof = latest(trigger).trigger().passive();
        assertThat(proof.covered()).isEqualTo(size);
        assertThat(proof.members()).extracting(Evidence.Member::agentId).containsExactly("a");
        assertThat(jdbc.queryForObject("SELECT value_double FROM monitor_metric_point WHERE probe_id=?",
                Double.class, average)).isEqualTo(20 + 75d / size);
    }

    @Test
    void currentIncidentEvidenceUsesTheMatchingMemberInsteadOfTheChartMaximum() {
        long trigger = rule(cluster("ANY"), "LTE", 15, 1, null, 1);
        sample(15, 99);
        engine.sweep();
        delivery.sweep();
        var incident = latest(trigger);
        sample(11, 94);
        engine.sweep();
        var reading = store.latest(incident).orElseThrow();
        assertThat(reading.runId()).isGreaterThan(incident.trigger().runId());
        assertThat(reading.value()).isEqualTo(11);
        assertThat(reading.passive().members()).extracting(Evidence.Member::agentId).containsExactly("a");
        assertThat(latest(trigger).trigger().value()).isEqualTo(15);
        rejoin();
        assertThat(context.findBySession(incident.sessionId()).orElseThrow().latest()).isEqualTo(incident.trigger());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejoinAfterAdmissionRejectsTheWorkerBind() {
        long trigger = rule(cluster("ANY"), "GT", 80, 1, null, 1);
        sample(92, 20);
        engine.sweep();
        delivery.sweep();
        var incident = latest(trigger);
        var chat = mock(AiChatService.class);
        ObjectProvider<AiChatService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(chat);
        var worker = new AiOpsSessionWorker(store, targets, context, mock(AiOpsChatSessions.class),
                new ChatRunRepository(jdbc), mock(ChatModelFactory.class), provider, tx);
        doAnswer(call -> {
            rejoin();
            BiConsumer<String, String> bind = call.getArgument(3);
            bind.accept("stale", incident.sessionId());
            return null;
        }).when(chat).startOperationsRun(any(), eq(71L), eq("ai-ops"), any());
        worker.sweep();
        verify(chat).startOperationsRun(any(), eq(71L), eq("ai-ops"), any());
        var start = store.start(incident.sessionId()).orElseThrow();
        assertThat(start.status()).isEqualTo("FAILED");
        assertThat(start.runId()).isNull();
    }

    @Test
    void rejoinBetweenWindowsRetiresInsteadOfRecoveringAndOldGrantsCannotAdmit() {
        long probe = cluster("ANY");
        long trigger = rule(probe, "GT", 80, 2, null, 1);
        sample(91, 10);
        engine.sweep();
        rejoin();
        sample(95, 10);
        engine.sweep();
        assertThat(count("monitor_delivery")).isZero();
        sample(92, 10);
        engine.sweep();
        delivery.sweep();
        var old = latest(trigger);
        assertThat(context.canStart(store.plan(17, false), old)).isTrue();
        rejoin();
        assertThat(context.canStart(store.plan(17, false), old)).isFalse();
        sample(15, 20);
        engine.sweep();
        delivery.sweep();
        assertThat(latest(trigger).status()).isEqualTo("RETIRED");
        assertThat(store.start(old.sessionId()).orElseThrow().status()).isEqualTo("CANCELLED");
        assertThat(count("monitor_trigger WHERE firing=FALSE AND last_recovered_at IS NULL")).isOne();
        assertThat(count("monitor_delivery WHERE edge='RECOVERED'")).isZero();
        sample(94, 20);
        sample(95, 20);
        engine.sweep();
        delivery.sweep();
        var fresh = latest(trigger);
        assertThat(fresh.id()).isNotEqualTo(old.id());
        assertThat(fresh.bindingRevision()).isGreaterThan(old.bindingRevision());
        assertThat(fresh.previousSessionId()).isNull();
        assertThat(fresh.trigger().passive().scope()).isNotEqualTo(old.trigger().passive().scope());
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='b'");
        assertThat(context.canStart(store.plan(17, false), fresh)).isFalse();
        sample(20, 20);
        engine.sweep();
        assertThat(latest(trigger).status()).isEqualTo("RETIRED");
    }

    @Test
    void activationDeliveryAndProjectionAllRequireTheExplicitClusterAndExactContract() {
        long probe = cluster("ANY");
        jdbc.update("UPDATE ai_ops_plan SET definition_json=?", plan("agent", "a"));
        assertThatThrownBy(() -> rule(probe, "GT", 80, 1, null, 1))
                .isInstanceOf(BusinessException.class).hasMessage("MONITOR_TARGET_OUT_OF_SCOPE");
        jdbc.update("UPDATE ai_ops_plan SET definition_json=?", plan("cluster", "12"));
        rule(probe, "GT", 80, 1, null, 1);
        sample(90, 30);
        engine.sweep();
        rejoin();
        delivery.sweep();
        assertThat(count("monitor_delivery WHERE status='SKIPPED'")).isOne();
        sample(91, 30);
        engine.sweep();
        jdbc.update("UPDATE ai_ops_plan SET definition_json=?", plan("cluster", "13"));
        delivery.sweep();
        assertThat(count("ai_ops_incident")).isZero();
        assertThat(projection.plan(71, 17).items().get(0).rules().get(0).reason()).isEqualTo("OUT_OF_SCOPE");
        assertThat(projection.page(71, 1, 20, new MonitorProjection.Filter(null, null, null,
                "inactive", null, null, null, null)).total()).isOne();
        jdbc.update("UPDATE ai_ops_plan SET definition_json=?", plan("cluster", "12"));
        jdbc.update("UPDATE monitor_probe SET result_contract_json='{\"metrics\":[{\"key\":\"cpu_percent\",\"unit\":\"ms\"}]}'");
        assertThatThrownBy(() -> rule(probe, "LT", 20, 1, null, 1)).hasMessage("MONITOR_CONTRACT_INVALID");
        assertThat(projection.plan(71, 17).items().get(0).canAddRule()).isFalse();
    }

    @Test
    void triggerFenceClearsMemberCountsButPreservesAnOpenEpisodesEvidence() {
        long probe = cluster("ANY");
        long trigger = rule(probe, "GT", 80, 2, null, 1);
        sample(90, 20);
        engine.sweep();
        commands.enabled(71, trigger, 1, false);
        commands.enabled(71, trigger, 2, true);
        sample(91, 20);
        engine.sweep();
        assertThat(count("monitor_delivery")).isZero();
        sample(92, 20);
        engine.sweep();
        delivery.sweep();
        var original = latest(trigger);
        commands.enabled(71, trigger, 3, false);
        recordHeartbeat(65, 20);
        commands.enabled(71, trigger, 4, true);
        tick();
        engine.sweep();
        delivery.sweep();
        assertThat(latest(trigger).status()).isEqualTo("FIRING");
        assertThat(store.latest(original).orElse(original.latest())).isEqualTo(original.latest());
        sample(70, 20);
        engine.sweep();
        delivery.sweep();
        assertThat(latest(trigger).id()).isEqualTo(original.id());
        assertThat(latest(trigger).status()).isEqualTo("RECOVERED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"wake", "subscription", "trigger", "form", "exclusive"})
    void heartbeatDuringPauseCannotWakeOrRearmAfterResumeEvenWhenTheRunIsNew(String command) {
        secondPlan();
        long probe = heartbeat();
        boolean shared = "wake".equals(command) || "subscription".equals(command);
        long trigger = commands.create(71, probe, cpu("first", null, true, shared ? List.of(17L, 18L) : List.of(17L)));
        if (!shared) commands.create(71, probe, cpu("sibling", null, true, List.of(18L)));
        long sub = jdbc.queryForObject("SELECT id FROM monitor_subscription WHERE plan_id=17", Long.class);
        BiConsumer<Long, Boolean> toggle = switch (command) {
            case "wake", "exclusive" -> (version, enabled) ->
                    commands.wake(71, 17, version, enabled, "exclusive".equals(command));
            case "subscription" -> (version, enabled) -> commands.subscriptionEnabled(71, sub, version, enabled);
            case "trigger" -> (version, enabled) -> commands.enabled(71, trigger, version, enabled);
            case "form" -> (version, enabled) ->
                    commands.update(71, trigger, cpu("edit:" + version, version, enabled, List.of(17L)));
            default -> throw new AssertionError(command);
        };
        toggle.accept(1L, false);
        recordHeartbeat(95, 20);
        toggle.accept(2L, true);
        tick();
        new MonitorTriggerEngine(store, tx).sweep();
        delivery.sweep();
        assertThat(count("monitor_probe_run WHERE reading_valid=TRUE")).isOne();
        assertThat(count("monitor_delivery WHERE subscription_id=" + sub)).isZero();
        assertThat(count("ai_ops_start WHERE plan_id=18 AND status='PENDING'")).isOne();
        if (!shared) assertThat(count("monitor_trigger WHERE id=" + trigger + " AND hit_count=0 AND firing=FALSE")).isOne();

        sample(94, 20);
        engine.sweep();
        delivery.sweep();
        var original = incident(trigger, 17);
        assertThat(original.trigger().value()).isEqualTo(94);
        assertThat(original.trigger().passive().members().get(0).receivedAt()).isNotNull();
        toggle.accept(3L, false);
        recordHeartbeat(96, 20);
        toggle.accept(4L, true);
        tick();
        engine.sweep();
        delivery.sweep();
        assertThat(store.start(original.sessionId()).orElseThrow().status()).isEqualTo("CANCELLED");
        assertThat(count("ai_ops_start WHERE plan_id=18 AND status='PENDING'")).isOne();
        sample(97, 20);
        engine.sweep();
        delivery.sweep();
        var rearmed = incident(trigger, 17);
        assertThat(rearmed.id()).isEqualTo(original.id());
        assertThat(rearmed.trigger()).isEqualTo(original.trigger());
        assertThat(rearmed.latest().value()).isEqualTo(97);
        assertThat(store.start(original.sessionId()).orElseThrow().status()).isEqualTo("PENDING");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothHeartbeatClocksMustStrictlyClearTheMicrosecondBoundary(boolean sampleOnBoundary) {
        long trigger = rule(heartbeat(), "GT", 80, 1, null, 1);
        commands.enabled(71, trigger, 1, false);
        commands.enabled(71, trigger, 2, true);
        LocalDateTime fence = jdbc.queryForObject("SELECT measure_after FROM monitor_trigger", LocalDateTime.class);
        LocalDateTime later = fence.plusNanos(1_000);
        jdbc.update("""
                UPDATE agent SET metric_generation=3,metric_sample_id='boundary',cpu_usage=95,
                    metric_sampled_at=?,metric_received_at=? WHERE id='a'
                """, sampleOnBoundary ? fence : later, sampleOnBoundary ? later : fence);
        tick();
        engine.sweep();
        assertThat(count("monitor_probe_run WHERE reading_valid=TRUE")).isOne();
        assertThat(count("monitor_delivery")).isZero();
        sample(93, 20);
        engine.sweep();
        assertThat(count("monitor_delivery")).isOne();
    }

    @Test
    void newAttachmentDoesNotInheritAnEarlierHeartbeatOrMoveAnExistingConsumersFence() {
        secondPlan();
        long probe = heartbeat();
        long trigger = commands.create(71, probe, cpu("original", null, true, List.of(17L)));
        recordHeartbeat(93, 20);
        commands.update(71, trigger, cpu("attach", 1L, true, List.of(17L, 18L)));
        tick();
        engine.sweep();
        delivery.sweep();
        assertThat(incident(trigger, 17).trigger().value()).isEqualTo(93);
        assertThat(count("ai_ops_start WHERE plan_id=18")).isZero();
        sample(98, 20);
        engine.sweep();
        delivery.sweep();
        assertThat(incident(trigger, 18).trigger().value()).isEqualTo(98);
        assertThat(count("ai_ops_start")).isEqualTo(2);
    }

    @Test
    void mixedWindowFiltersAnyEvidenceAndWithholdsAverageOnlyForTheResumedPlan() {
        secondPlan();
        long any = commands.create(71, cluster("ANY"), cpu("any", null, true, List.of(17L, 18L)));
        long mean = commands.create(71, cluster("AVERAGE"), cpu("mean", null, true, List.of(17L, 18L)));
        commands.wake(71, 17, 1, false);
        recordHeartbeat(99, 20);
        commands.wake(71, 17, 2, true);
        jdbc.update("""
                UPDATE agent SET metric_sample_id='new:b',cpu_usage=85,metric_sampled_at=CURRENT_TIMESTAMP(6),
                    metric_received_at=CURRENT_TIMESTAMP(6) WHERE id='b'
                """);
        tick();
        engine.sweep();
        delivery.sweep();
        var filtered = incident(any, 17).trigger();
        assertThat(filtered.value()).isEqualTo(85);
        assertThat(filtered.passive().covered()).isOne();
        assertThat(filtered.passive().expected()).isEqualTo(2);
        assertThat(filtered.passive().members()).extracting(Evidence.Member::agentId).containsExactly("b");
        assertThat(incident(any, 18).trigger().value()).isEqualTo(99);
        assertThat(incident(any, 18).trigger().passive().covered()).isEqualTo(2);
        assertThat(incident(mean, 18).trigger().value()).isEqualTo(92);
        assertThat(count("ai_ops_start WHERE plan_id=17")).isOne();
        sample(90, 94);
        engine.sweep();
        delivery.sweep();
        assertThat(incident(mean, 17).trigger().runId()).isGreaterThan(filtered.runId());
        assertThat(count("ai_ops_start")).isEqualTo(4);
    }

    @Test
    void windowedClusterRetainsTheSelectedEvidenceButCannotCarryItAcrossMembershipChanges() {
        long probe = cluster("ANY");
        long trigger = commands.create(71, probe, new MonitorTriggerCommands.Input("latest", 0, null, "CPU",
                "cpu_percent", "GT", 80, 1, null, 1, true, List.of(17L), List.of(), null, 20));
        sample(99, 20);
        windowSlot(0);
        rejoin();
        sample(null, null);
        windowSlot(10);
        assertThat(count("monitor_delivery")).isZero();
        sample(20, 94);
        windowSlot(20);
        long selected = jdbc.queryForObject("SELECT MAX(id) FROM monitor_probe_run", Long.class);
        assertThat(count("monitor_delivery")).isZero();
        sample(null, null);
        windowSlot(30);
        delivery.sweep();
        var proof = latest(trigger).trigger();
        assertThat(proof.runId()).isEqualTo(selected);
        assertThat(proof.passive().members()).extracting(Evidence.Member::agentId).containsExactly("b");
        var incident = latest(trigger);
        sample(20, 25);
        windowSlot(40);
        assertThat(store.latest(incident)).isEmpty();
        sample(98, 15);
        windowSlot(50);
        assertThat(store.latest(incident).orElseThrow().value()).isEqualTo(98);
        sample(10, 20);
        windowSlot(60);
        assertThat(store.latest(incident).orElseThrow().value()).isEqualTo(98);
        recordHeartbeat(99, 86);
        jdbc.update("UPDATE agent SET metric_sample_id=? WHERE id='a'", "reading:" + (sequence - 2) + ":a");
        tick();
        windowSlot(70);
        var current = store.latest(incident).orElseThrow();
        assertThat(current.value()).isEqualTo(86);
        assertThat(current.passive().covered()).isOne();
        assertThat(current.passive().members()).extracting(Evidence.Member::agentId).containsExactly("b");
    }

    private void windowSlot(int second) {
        jdbc.update("UPDATE monitor_probe_run SET scheduled_for=? WHERE evaluation_state='PENDING'",
                java.time.LocalDateTime.of(2026, 1, 1, 0, 0).plusSeconds(second));
        engine.sweep();
    }

    @Test
    void repeatedMemberCannotReplaceAnOpenIncidentsHostOrAverageEvidence() {
        long host = rule(heartbeat(), "GT", 80, 1, null, 1);
        long mean = rule(cluster("AVERAGE"), "GT", 80, 1, null, 1);
        sample(90, 94);
        engine.sweep();
        delivery.sweep();
        var local = latest(host);
        var group = latest(mean);
        recordHeartbeat(10, 20);
        jdbc.update("UPDATE agent SET metric_sample_id=? WHERE id='a'", "reading:" + (sequence - 1) + ":a");
        tick();
        engine.sweep();
        assertThat(count("monitor_trigger WHERE firing=TRUE")).isEqualTo(2);
        assertThat(store.latest(local)).contains(local.trigger());
        assertThat(store.latest(group)).contains(group.trigger());
        sample(95, 99);
        engine.sweep();
        assertThat(store.latest(local).orElseThrow().value()).isEqualTo(95);
        assertThat(store.latest(group).orElseThrow().value()).isEqualTo(97);
    }

    @Test
    void heartbeatMustMatchGenerationAndMetricProvenance() {
        long probe = heartbeat();
        long trigger = rule(probe, "GT", 80, 1, null, 1);
        sample(91, 0);
        engine.sweep();
        delivery.sweep();
        var incident = latest(trigger);
        assertThat(incident.trigger().passive().aggregation()).isEqualTo("HOST");
        assertThat(incident.trigger().observationGeneration()).isEqualTo(3L);
        sample(0, 0);
        jdbc.update("""
                UPDATE monitor_probe_run SET result_json=REPLACE(result_json,'"agentId":"a"','"agentId":"b"')
                WHERE evaluation_state='PENDING'
                """);
        engine.sweep();
        assertThat(count("monitor_trigger WHERE firing=TRUE")).isOne();
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'");
        assertThat(context.canStart(store.plan(17, false), incident)).isFalse();
        assertThatThrownBy(() -> rule(probe, "GT", 90, 1, null, 1)).hasMessage("MONITOR_TARGET_CHANGED");
    }

    private String plan(String type, String target) {
        return store.json(new AiOpsModels.PlanInput("check", "investigate", type, List.of(target), List.of(),
                true, false, List.of(), null, null, List.of()));
    }

    private void secondPlan() {
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                VALUES(18,71,1,'also investigate',?,TRUE)
                """, plan("cluster", "12"));
    }

    private long heartbeat() {
        when(targets.current(any(), eq(71L), eq("a"), eq(3L))).thenReturn(true);
        return sources.create(71, new MonitorPassiveSources.Input("agent", "a", "cpu_percent", "HOST", 10, "CPU"));
    }

    private MonitorTriggerCommands.Input cpu(String key, Long version, boolean enabled, List<Long> plans) {
        return new MonitorTriggerCommands.Input(key, 0, version, "CPU", "cpu_percent", "GT", 80, 1,
                null, 1, enabled, plans, List.of(), null);
    }

    private long cluster(String aggregation) {
        return sources.create(71, new MonitorPassiveSources.Input("cluster", "12", "cpu_percent", aggregation, 10, "CPU"));
    }

    private long rule(long probe, String comparator, int threshold, int hits, Double recovery, int clears) {
        return commands.create(71, probe, new MonitorTriggerCommands.Input(probe + ":" + comparator + ":" + threshold,
                0, null, "CPU", "cpu_percent", comparator, threshold, hits, recovery, clears,
                true, List.of(17L), List.of(), null));
    }

    private void rejoin() {
        jdbc.update("DELETE FROM cluster_agent WHERE agent_id='a'");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(12,'a',CURRENT_TIMESTAMP(6))");
        jdbc.update("UPDATE cluster SET membership_revision=membership_revision+2");
    }

    private void sample(Integer first, Integer second) {
        recordHeartbeat(first, second);
        tick();
    }

    private void recordHeartbeat(Integer first, Integer second) {
        String key = "reading:" + ++sequence + ":";
        jdbc.batchUpdate("""
                UPDATE agent SET metric_generation=3,metric_sample_id=?,
                    metric_sampled_at=CURRENT_TIMESTAMP(6),metric_received_at=CURRENT_TIMESTAMP(6),
                    cpu_usage=? WHERE id=?
                """, List.of(new Object[]{key + "a", first, "a"}, new Object[]{key + "b", second, "b"}));
    }

    private void tick() {
        jdbc.update("UPDATE monitor_probe SET next_run_at=CURRENT_TIMESTAMP(6)");
        sampler.sweep();
    }

    private int count(String from) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class);
    }

    private AiOpsStore.IncidentRow latest(long trigger) {
        long id = jdbc.queryForObject("SELECT MAX(id) FROM ai_ops_incident WHERE trigger_id=?", Long.class, trigger);
        return store.incident(id).orElseThrow();
    }

    private AiOpsStore.IncidentRow incident(long trigger, long plan) {
        long id = jdbc.queryForObject("SELECT id FROM ai_ops_incident WHERE trigger_id=? AND plan_id=?",
                Long.class, trigger, plan);
        return store.incident(id).orElseThrow();
    }
}
