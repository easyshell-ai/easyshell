package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.NoticeEvent;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorRunCompleted;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.HostPermissionQueryService;
import com.easyshell.server.support.TemplateH2Database;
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
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static com.easyshell.server.ai.ops.MonitorAlertAdoption.Action.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real completion event, durable evaluator, delivery and chat admission, without background schedulers. */
@SpringJUnitConfig
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MonitorTriggerPipelineTest {
    private static final long OWNER = 451;
    private static final String HOST = "worker-1";
    private static final long GENERATION = 9;
    private static final String CONTRACT = """
            {"metrics":[{"key":"cpu","unit":"%","jsonPath":"$.cpu"},{"key":"memory","unit":"%","jsonPath":"$.memory"}]}
            """;
    private static final String ALERT = "{\"metric\":\"cpu\",\"comparator\":\"GT\",\"threshold\":80}";

    @Configuration
    @EnableTransactionManagement
    @Import({AiOpsStore.class, AiOpsTargets.class, AiOpsIncidents.class, AiOpsIncidentContext.class,
            AiOpsFaultGroups.class, AiOpsSessionWorker.class, ChatRunRepository.class, LiteUserAccess.class,
            HostAclService.class, HostPermissionQueryService.class, HostIdentityService.class,
            MonitorTriggerCommands.class, MonitorTriggerEngine.class, MonitorTriggerDelivery.class,
            MonitorAlertAdoption.class, MonitorProbeAccess.class, MonitorProjection.class, MonitorProjectionQueries.class})
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        }
        @Bean JdbcTemplate jdbc(DataSource data) { return new JdbcTemplate(data); }
        @Bean DataSourceTransactionManager manager(DataSource data) { return new DataSourceTransactionManager(data); }
        @Bean TransactionTemplate tx(DataSourceTransactionManager manager) { return new TransactionTemplate(manager); }
        @Bean ObjectMapper mapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @MockitoBean UserRepository users;
    @MockitoBean AgentRepository agents;
    @MockitoBean ClusterAgentRepository memberships;
    @MockitoBean AiChatService chat;
    @MockitoBean AiOpsChatSessions sessions;
    @MockitoBean ChatModelFactory models;
    @MockitoBean ChatNotificationService notifications;
    @MockitoBean ChannelMessageRouter channels;
    @Autowired JdbcTemplate jdbc;
    @Autowired AiOpsStore store;
    @Autowired TransactionTemplate tx;
    @Autowired ApplicationEventPublisher events;
    @Autowired MonitorTriggerCommands commands;
    @Autowired MonitorTriggerEngine engine;
    @Autowired MonitorTriggerDelivery delivery;
    @Autowired AiOpsSessionWorker worker;
    @Autowired AiOpsIncidents incidents;
    @Autowired AiOpsIncidentContext context;
    @Autowired MonitorProjection projection;
    @Autowired MonitorAlertAdoption adoption;
    @Autowired MonitorProbeAccess access;
    private long probe;

    @BeforeEach
    void setup() {
        for (String table : List.of("monitor_delivery", "monitor_subscription_change", "monitor_subscription",
                "monitor_trigger_change", "monitor_trigger_request", "monitor_trigger", "monitor_metric_point",
                "monitor_probe_run", "monitor_probe", "ai_ops_start", "ai_ops_incident", "ai_ops_plan",
                "ai_ops_collector_consent", "ai_ops_rule_instance")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("DELETE FROM host_identity WHERE agent_id=?", HOST);
        jdbc.update("DELETE FROM agent WHERE id=?", HOST);
        jdbc.update("DELETE FROM sys_user WHERE id=?", OWNER);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES (?,'operator','unused','USER',1)", OWNER);
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES (?,'node','192.0.2.2',1)", HOST);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES (?,?,1)", HOST, GENERATION);
        var user = new User();
        user.setId(OWNER);
        user.setStatus(1);
        when(users.findById(OWNER)).thenReturn(Optional.of(user));
        when(models.resolveModel(null, null)).thenReturn(new ChatModelFactory.ResolvedModel(null, "test", "test"));
        doAnswer(call -> {
            AiChatRequest request = call.getArgument(0);
            BiConsumer<String, String> bind = call.getArgument(3);
            bind.accept(UUID.randomUUID().toString(), request.getSessionId());
            return null;
        }).when(chat).startOperationsRun(any(), eq(OWNER), eq("ai-ops"), any());
        probe = store.insert("""
                INSERT INTO monitor_probe(name,kind,target,target_agent_id,target_generation,script_content,
                    result_contract_json,interval_seconds,timeout_seconds,created_by,version,collection_revision)
                VALUES('Resources','SHELL',?,?,?,'echo resources',?,60,5,?,7,3)
                """, HOST, HOST, GENERATION, CONTRACT, OWNER);
    }

    @Test
    void oneUntrustedShellSampleFansOutAndRecoversEachConditionIndependently() {
        long first = plan("on-call");
        long second = plan("capacity");
        long cpu = commands.create(OWNER, probe, input("cpu", 80, null, first, second));
        long memory = commands.create(OWNER, probe, input("memory", 70, null, first));
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE id=? AND trigger_mode='LEGACY'", probe)).isOne();
        long shared = sample(90, 75);
        assertThat(jdbc.queryForList("SELECT evaluation_state FROM monitor_probe_run", String.class))
                .containsExactly("PENDING");
        drain();
        var a = incident(cpu, first);
        var b = incident(cpu, second);
        var c = incident(memory, first);
        assertThat(List.of(a, b, c)).extracting(i -> i.trigger().runId()).containsOnly(shared);
        assertThat(List.of(a, b, c)).extracting(i -> i.trigger().metric()).containsExactly("cpu", "cpu", "memory");
        assertThat(List.of(a.sessionId(), b.sessionId(), c.sessionId())).doesNotHaveDuplicates();
        assertThat(List.of(a.subscriptionId(), b.subscriptionId(), c.subscriptionId())).doesNotHaveDuplicates();
        assertThat(projection.children(OWNER, probe, 1, 50).items()).flatExtracting(MonitorViews.RuleView::subscriptions)
                .extracting(MonitorViews.SubscriptionView::incidentId).containsExactlyInAnyOrder(a.id(), b.id(), c.id());
        assertThat(context.resolveRepairScope(new AiOpsRepairScope.Binding(OWNER, a.sessionId(), first,
                a.id(), HOST, GENERATION), true)).isEmpty();

        tx.executeWithoutResult(s -> events.publishEvent(new MonitorRunCompleted(probe, a.trigger().probeVersion(), shared, true)));
        drain();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe_run")).isOne();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start WHERE status='RUNNING'")).isEqualTo(3);
        verify(chat, times(3)).startOperationsRun(any(), eq(OWNER), eq("ai-ops"), any());
        sample(null, null);
        drain();
        assertThat(incidents.list(null, null, 10)).extracting(AiOpsModels.Incident::status)
                .containsExactly("FIRING", "FIRING", "FIRING");
        long cpuCleared = sample(65, 81);
        drain();
        for (var cpuEvent : List.of(a, b)) {
            var recovered = incidents.detail(cpuEvent.id());
            assertThat(recovered.status()).isEqualTo("RECOVERED");
            assertThat(recovered.recovery().runId()).isEqualTo(cpuCleared);
        }
        commands.update(OWNER, cpu, input("cpu", 95, version(cpu), first, second));
        sample(90, 84);
        drain();
        assertThat(incident(memory, first).sessionId()).isEqualTo(c.sessionId());
        assertThat(context.findBySession(c.sessionId()).orElseThrow().active()).isTrue();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start")).isEqualTo(3);
        long secondEpisode = sample(98, 40);
        drain();
        assertThat(incidents.detail(c.id()).recovery().runId()).isEqualTo(secondEpisode);
        assertThat(incident(cpu, first).trigger().threshold()).isEqualTo(95);
        assertThat(incident(cpu, second).trigger().runId()).isEqualTo(secondEpisode);
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start")).isEqualTo(5);
    }

    @Test
    void pauseAcrossDeliveryRearmsOnlyOnFreshEvidenceAndRevisionFencesSurviveRawTrim() {
        long first = plan("first");
        long second = plan("second");
        long cpu = commands.create(OWNER, probe, input("cpu", 80, null, first, second));
        long sub = number("SELECT id FROM monitor_subscription WHERE trigger_id=? AND plan_id=?", cpu, first);
        sample(95, 30);
        engine.evaluate(probe);
        assertThat(number("SELECT COUNT(*) FROM monitor_delivery WHERE status='PENDING'")).isEqualTo(2);
        commands.subscriptionEnabled(OWNER, sub, subscriptionVersion(sub), false);
        commands.subscriptionEnabled(OWNER, sub, subscriptionVersion(sub), true);
        drain();
        assertThat(incidents.list(first, null, 10)).isEmpty();
        var uninterrupted = incident(cpu, second);
        long fresh = sample(94, 30);
        drain();
        var resumed = incident(cpu, first);
        assertThat(resumed.trigger().runId()).isEqualTo(fresh);
        assertThat(incident(cpu, second).sessionId()).isEqualTo(uninterrupted.sessionId());
        assertThat(number("SELECT COUNT(*) FROM monitor_delivery WHERE edge='FIRING'")).isEqualTo(2);
        jdbc.update("DELETE FROM monitor_metric_point WHERE probe_id=?", probe);
        jdbc.update("DELETE FROM monitor_probe_run WHERE probe_id=?", probe);
        jdbc.update("UPDATE monitor_probe SET version=version+1 WHERE id=?", probe);
        assertThat(context.findBySession(resumed.sessionId()).orElseThrow().active()).isTrue();
        jdbc.update("UPDATE monitor_probe SET collection_revision=4,consume_shell_version=4 WHERE id=?", probe);
        assertThat(context.findBySession(resumed.sessionId()).orElseThrow().active()).isFalse();
        assertThat(context.findBySession(uninterrupted.sessionId()).orElseThrow().active()).isFalse();
        verify(chat, times(2)).startOperationsRun(any(), eq(OWNER), eq("ai-ops"), any());
    }

    @Test
    void planWakeFenceAndHostRotationRejectOnlyStaleStarts() {
        long first = plan("paused");
        long second = plan("eligible");
        long cpu = commands.create(OWNER, probe, input("cpu", 80, null, first, second));
        sample(93, 30);
        commands.wake(OWNER, first, 1, false);
        commands.wake(OWNER, first, 2, true);
        drain();
        assertThat(incidents.list(first, null, 10)).isEmpty();
        var other = incident(cpu, second);
        long fresh = sample(94, 30);
        engine.sweep();
        delivery.sweep();
        var pending = incident(cpu, first);
        assertThat(pending.trigger().runId()).isEqualTo(fresh);
        assertThat(pending.wakeVersion()).isEqualTo(3);
        assertThat(context.findBySession(other.sessionId()).orElseThrow().active()).isTrue();
        jdbc.update("UPDATE host_identity SET generation=generation+1 WHERE agent_id=?", HOST);
        worker.sweep();
        assertThat(store.start(pending.sessionId()).orElseThrow().status()).isEqualTo("CANCELLED");
        assertThat(context.findBySession(other.sessionId()).orElseThrow().active()).isFalse();
        verify(chat).startOperationsRun(any(), eq(OWNER), eq("ai-ops"), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"subscription", "trigger", "form", "wake"})
    void pauseCancelsPendingStartBeforeWorkerAndFreshBreachRearmsSameSession(String command) {
        long first = plan("first");
        long second = plan("second");
        long cpu = commands.create(OWNER, probe, input("cpu", 80, null, first, second));
        long memory = commands.create(OWNER, probe, input("memory", 70, null, second));
        sample(91, 81);
        engine.sweep();
        delivery.sweep();
        var original = incident(cpu, first);
        assertThat(original.start().status()).isEqualTo("PENDING");
        long sub = original.subscriptionId();
        Consumer<Boolean> toggle = switch (command) {
            case "subscription" -> enabled -> commands.subscriptionEnabled(OWNER, sub, subscriptionVersion(sub), enabled);
            case "trigger" -> enabled -> commands.enabled(OWNER, cpu, version(cpu), enabled);
            case "form" -> enabled -> commands.update(OWNER, cpu, new MonitorTriggerCommands.Input(
                    UUID.randomUUID().toString(), probeVersion(), version(cpu), "cpu", "cpu", "GT", 80,
                    1, null, 1, enabled, List.of(first, second), List.of(), true));
            case "wake" -> enabled -> commands.wake(OWNER, first, store.plan(first, false).wakeVersion(), enabled);
            default -> throw new AssertionError(command);
        };
        toggle.accept(false);
        assertThat(incident(cpu, first).start().status()).isEqualTo("CANCELLED");
        assertThat(incident(cpu, second).start().status()).isEqualTo(
                command.equals("trigger") || command.equals("form") ? "CANCELLED" : "PENDING");
        assertThat(incident(memory, second).start().status()).isEqualTo("PENDING");
        sample(92, 82);
        toggle.accept(true);
        drain();
        assertThat(incident(cpu, first).start().status()).isEqualTo("CANCELLED");

        long fresh = sample(93, 83);
        drain();
        var rearmed = incident(cpu, first);
        assertThat(rearmed.id()).isEqualTo(original.id());
        assertThat(rearmed.sessionId()).isEqualTo(original.sessionId());
        assertThat(rearmed.trigger()).isEqualTo(original.trigger());
        assertThat(rearmed.latest().runId()).isEqualTo(fresh);
        assertThat(rearmed.start().status()).isEqualTo("RUNNING");
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start")).isEqualTo(3);
        verify(chat, times(3)).startOperationsRun(any(), eq(OWNER), eq("ai-ops"), any());
    }

    @Test
    void withdrawingShellCancelsPendingStartsBeforeRetiringTheirBindings() {
        long plan = plan("on-call");
        commands.create(OWNER, probe, input("cpu", 80, null, plan));
        commands.create(OWNER, probe, input("memory", 70, null, plan));
        sample(91, 81);
        engine.sweep();
        delivery.sweep();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start WHERE status='PENDING'")).isEqualTo(2);
        commands.withdrawShell(OWNER, probe, probeVersion());
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start WHERE status='CANCELLED'")).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM ai_ops_incident WHERE status='RETIRED'")).isEqualTo(2);
        worker.sweep();
        verifyNoInteractions(chat);
    }

    @Test
    void shadowConsumesOnlyNewSamplesAndCutoverAndRollbackMoveOneBoundary() {
        jdbc.update("UPDATE monitor_probe SET alert_json=?,alert_state='RESOLVED' WHERE id=?", ALERT, probe);
        long old = sample(65, 10);
        var shadow = change(SHADOW, null);
        assertThat(shadow.mode()).isEqualTo("SHADOW");
        assertThat(shadow.afterRunId()).isEqualTo(old);
        assertThatThrownBy(() -> change(CUTOVER, shadow.triggerId())).hasMessage("MONITOR_SHADOW_READING_REQUIRED");
        sample(95, 10);
        assertThatThrownBy(() -> change(CUTOVER, shadow.triggerId())).hasMessage("MONITOR_EVALUATION_PENDING");
        drain();
        assertThatThrownBy(() -> change(CUTOVER, shadow.triggerId())).hasMessage("MONITOR_ALERT_ACTIVE");
        long clear = sample(63, 10);
        drain();
        assertThat(number("SELECT COUNT(*) FROM monitor_delivery")).isZero();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe_run")).isEqualTo(3);
        verifyNoInteractions(notifications, channels, chat);
        var active = change(CUTOVER, shadow.triggerId());
        assertThat(active.mode()).isEqualTo("ACTIVE");
        assertThat(active.afterRunId()).isEqualTo(clear);
        assertThat(projection.children(OWNER, probe, 1, 50).items()).extracting(MonitorViews.RuleView::source)
                .containsExactly("TRIGGER");
        when(notifications.monitorAlert(eq(OWNER), eq(probe), anyString(), anyString(), anyString(), any(NoticeEvent.class)))
                .thenReturn(true);
        sample(90, 10);
        drain();
        assertThatThrownBy(() -> change(ROLLBACK, active.triggerId())).hasMessage("MONITOR_ALERT_ACTIVE");
        long recovered = sample(70, 10);
        engine.sweep();
        assertThatThrownBy(() -> change(ROLLBACK, active.triggerId())).hasMessage("MONITOR_DELIVERY_PENDING");
        delivery.sweep();
        var rolledBack = change(ROLLBACK, active.triggerId());
        assertThat(rolledBack.mode()).isEqualTo("LEGACY");
        assertThat(rolledBack.afterRunId()).isEqualTo(recovered);
        assertThat(number("""
                SELECT COUNT(*) FROM monitor_probe WHERE id=? AND consume_shell_version IS NULL
                    AND alert_json=? AND alert_state='RESOLVED' AND collection_revision=3
                """, probe, ALERT)).isOne();
        assertThat(projection.children(OWNER, probe, 1, 50).items()).extracting(MonitorViews.RuleView::source)
                .containsExactly("ALERT");
        sample(95, 10);
        drain();
        var events = org.mockito.ArgumentCaptor.forClass(NoticeEvent.class);
        verify(notifications, times(2)).monitorAlert(eq(OWNER), eq(probe), anyString(), anyString(), anyString(), events.capture());
        assertThat(events.getAllValues()).extracting(NoticeEvent::eventCode)
                .containsExactly(NoticeEvent.Code.MONITOR_FIRING, NoticeEvent.Code.MONITOR_RECOVERED);
        assertThat(events.getAllValues()).extracting(e -> ((NoticeEvent.Measurement) e.eventParams()).current())
                .containsExactly(90.0, 70.0);
        assertThat(jdbc.queryForList("SELECT edge FROM monitor_delivery WHERE status='SENT' ORDER BY id", String.class))
                .containsExactly("FIRING", "RECOVERED");
        verifyNoInteractions(chat);
    }

    @Test
    void manualHandoffRejectsHiddenOwnershipUnresolvedWorkAndLossyDowngrades() {
        jdbc.update("UPDATE monitor_probe SET alert_json=?,alert_state='FIRING' WHERE id=?", ALERT, probe);
        assertThatThrownBy(() -> change(SHADOW, null)).hasMessage("MONITOR_ALERT_ACTIVE");
        jdbc.update("UPDATE monitor_probe SET alert_state=NULL,managed=TRUE WHERE id=?", probe);
        assertThatThrownBy(() -> change(SHADOW, null)).hasMessage("MONITOR_PROBE_NOT_FOUND");
        jdbc.update("UPDATE monitor_probe SET managed=FALSE,created_by=? WHERE id=?", OWNER + 1, probe);
        assertThatThrownBy(() -> change(SHADOW, null)).hasMessage("MONITOR_PROBE_NOT_FOUND");
        jdbc.update("UPDATE monitor_probe SET created_by=? WHERE id=?", OWNER, probe);
        assertThatThrownBy(() -> adoption.change(OWNER, probe, new MonitorAlertAdoption.Change(SHADOW, 7L, 3L, null, null, null)))
                .hasMessage("MONITOR_SHELL_NOT_AUTHORIZED");
        assertThatThrownBy(() -> adoption.change(OWNER, probe, new MonitorAlertAdoption.Change(SHADOW, 7L, 2L, null, true, null)))
                .hasMessage("MONITOR_PROBE_CHANGED");
        long unfinished = store.insert("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,dispatch_state) VALUES(?,7,'RUNNING','UNKNOWN')
                """, probe);
        assertThatThrownBy(() -> change(SHADOW, null)).hasMessage("MONITOR_DISPATCH_PENDING");
        jdbc.update("UPDATE monitor_probe_run SET status='UNKNOWN',dispatch_state='SETTLED' WHERE id=?", unfinished);
        jdbc.update("""
                INSERT INTO ai_ops_rule_instance(rule_id,plan_id,agent_id,generation,probe_id,rule_version,status)
                VALUES(1,2,?,?,?,1,'PAUSED')
                """, HOST, GENERATION, probe);
        assertThatThrownBy(() -> change(SHADOW, null)).hasMessage("MONITOR_REFERENCES_CHANGED");
        jdbc.update("DELETE FROM ai_ops_rule_instance WHERE probe_id=?", probe);
        jdbc.update("""
                INSERT INTO ai_ops_collector_consent(rule_id,plan_id,plan_version,pending_task_id,rule_fingerprint,probes_json)
                VALUES(1,2,1,'pending','original',?)
                """, store.json(List.of(new AiOpsCollectorApprovals.ProbeGrant(probe, HOST, GENERATION))));
        assertThatThrownBy(() -> change(SHADOW, null)).hasMessage("MONITOR_APPROVAL_PENDING");
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger")).isZero();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE trigger_mode='LEGACY' AND consume_shell_version IS NULL"))
                .isOne();
        jdbc.update("DELETE FROM ai_ops_collector_consent");

        var shadow = change(SHADOW, null);
        sample(30, 70);
        drain();
        var active = change(CUTOVER, shadow.triggerId());
        var before = access.impact(OWNER, probe);
        commands.create(OWNER, probe, input("memory", 65, null, plan("extra")));
        assertThatThrownBy(() -> change(ROLLBACK, active.triggerId())).hasMessage("MONITOR_ADOPTION_NOT_REVERSIBLE");
        assertThatThrownBy(() -> adoption.change(OWNER, probe, new MonitorAlertAdoption.Change(
                FREEZE, probeVersion(), 3L, active.triggerId(), null, before.token()))).hasMessage("MONITOR_IMPACT_CHANGED");
        var impact = access.impact(OWNER, probe);
        assertThat(impact.ruleCount()).isEqualTo(2);
        assertThat(impact.planCount()).isOne();
        assertThat(impact.adoptionTriggerId()).isEqualTo(active.triggerId());
        var frozen = adoption.change(OWNER, probe, new MonitorAlertAdoption.Change(
                FREEZE, probeVersion(), 3L, impact.adoptionTriggerId(), null, impact.token()));
        assertThat(frozen.frozen()).isTrue();
        assertThat(frozen.affectedRules()).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE trigger_mode='ACTIVE' AND enabled=FALSE")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE retired=FALSE")).isEqualTo(2);
        verifyNoInteractions(notifications, channels, chat);
    }

    private MonitorAlertAdoption.Result change(MonitorAlertAdoption.Action action, Long trigger) {
        return adoption.change(OWNER, probe, new MonitorAlertAdoption.Change(action, probeVersion(), 3L, trigger, true, null));
    }

    private long plan(String name) {
        var input = new AiOpsModels.PlanInput(name, "Investigate high utilization", "agent", List.of(HOST),
                List.of(), true, false, List.of(), null, null, List.of(), List.of(), false);
        return store.insert("INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled) VALUES(?,1,?,?,TRUE)",
                OWNER, name, store.json(input));
    }

    private MonitorTriggerCommands.Input input(String metric, double threshold, Long version, Long... plans) {
        return new MonitorTriggerCommands.Input(UUID.randomUUID().toString(), probeVersion(), version, metric,
                metric, "GT", threshold, 1, null, 1, true, List.of(plans), List.of(), true);
    }

    // The collector boundary: one committed run, its numeric points and the synchronous completion event.
    private long sample(Integer cpu, Integer memory) {
        return tx.execute(status -> {
            long version = number("SELECT version FROM monitor_probe WHERE id=? FOR UPDATE", probe);
            boolean valid = cpu != null;
            var metrics = valid ? Map.of("cpu", new Metric("cpu", cpu.doubleValue(), "%"),
                    "memory", new Metric("memory", memory.doubleValue(), "%")) : Map.<String, Metric>of();
            long run = store.insert("""
                    INSERT INTO monitor_probe_run(probe_id,probe_version,collection_revision,status,finished_at,result_json,trusted)
                    VALUES(?,?,3,?,CURRENT_TIMESTAMP(6),?,FALSE)
                    """, probe, version, valid ? "HEALTHY" : "UNKNOWN", store.json(metrics));
            for (var m : metrics.values()) {
                jdbc.update("""
                        INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit,recorded_at)
                        VALUES(?,?,?,?,?,CURRENT_TIMESTAMP(6))
                        """, probe, run, m.key(), m.value(), m.unit());
            }
            events.publishEvent(new MonitorRunCompleted(probe, version, run, valid));
            return run;
        });
    }

    private void drain() {
        engine.sweep();
        delivery.sweep();
        worker.sweep();
    }

    private AiOpsModels.Incident incident(long trigger, long plan) {
        return incidents.detail(number("""
                SELECT incident_id FROM monitor_subscription WHERE trigger_id=? AND plan_id=? AND retired=FALSE
                """, trigger, plan));
    }

    private long number(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private long probeVersion() { return number("SELECT version FROM monitor_probe WHERE id=?", probe); }
    private long version(long id) { return number("SELECT version FROM monitor_trigger WHERE id=?", id); }
    private long subscriptionVersion(long id) { return number("SELECT version FROM monitor_subscription WHERE id=?", id); }
}
