package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.controller.MonitorController;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.ai.ops.MonitorTriggerCommands.Input;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MonitorTriggerCommandsTest {
    private static final long OWNER = 41;
    private static final ActiveUser USER = new ActiveUser(OWNER, "owner");
    private static final ActiveUser OTHER = new ActiveUser(42L, "other");
    private final AiOpsTargets targets = mock(AiOpsTargets.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AiOpsStore store;
    private AiOpsPlans plans;
    private MonitorTriggerCommands commands;
    private MonitorProbeAccess access;
    private MonitorTriggerController api;

    @BeforeEach
    void setup() {
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        store = new AiOpsStore(jdbc, mapper);
        when(targets.actorActive(OWNER)).thenReturn(true);
        when(targets.actorActive(42)).thenReturn(true);
        plans = new AiOpsPlans(store, targets, null, null, mock(AiOpsRuleReconciler.class),
                mock(AiOpsChatSessions.class), null, null, null);
        commands = new MonitorTriggerCommands(store, targets);
        access = new MonitorProbeAccess(new MonitorProjectionQueries(store), store, targets);
        api = new MonitorTriggerController(commands, access);
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,version)
                VALUES(1,'endpoint','HTTP','https://example.test',60,5,41,0),
                      (2,'another','HTTP','https://example.test',60,5,42,0)
                """);
        for (long id : List.of(5L, 6L, 7L)) {
            jdbc.update("""
                    INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(?,?,1,'plan',?,TRUE)
                    """, id, id == 7 ? 42 : OWNER, store.json(plan(true)));
        }
    }

    @Test
    void concurrentRetryClaimsOneRuleAndNormalizedDestinations() throws Exception {
        Input input = input("first", null, 400, List.of(6L, 5L, 6L), "WeCom", "wechat-work", "inapp");
        var start = new CyclicBarrier(2);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var results = executor.invokeAll(List.of(() -> {
                start.await(5, TimeUnit.SECONDS);
                return create(input);
            }, () -> {
                start.await(5, TimeUnit.SECONDS);
                return create(input);
            }));
            assertThat(results.get(0).get()).isEqualTo(results.get(1).get());
        } finally {
            executor.shutdownNow();
        }
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger_change")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription_change")).isEqualTo(4);
        assertThat(jdbc.queryForList("SELECT destination FROM monitor_subscription", String.class))
                .containsExactlyInAnyOrder("PLAN:5", "PLAN:6", "NOTIFY:inapp", "NOTIFY:wechat-work");
        assertThatThrownBy(() -> create(input("first", null, 401, List.of(5L))))
                .hasMessage("MONITOR_REQUEST_KEY_CONFLICT");
        assertThatThrownBy(() -> tx.execute(s -> api.create(2, input, USER))).hasMessage("MONITOR_REQUEST_KEY_CONFLICT");
    }

    @Test
    void onlyChangedBindingsLoseTheirIncidentAndARealConditionEditDoesNotReuseTheEpisode() {
        run(10);
        long id = create(input("one", null, 400, List.of(5L, 6L)));
        assertThat(number("SELECT after_run_id FROM monitor_trigger")).isEqualTo(10);
        long first = subscription(5);
        long second = subscription(6);
        firing(id);
        run(11);
        tx.executeWithoutResult(s -> commands.subscriptionEnabled(OWNER, first, 1, false));
        var edit = input("rename", 1L, 400, List.of(5L), "inapp");
        assertThat(update(id, edit)).isEqualTo(id);
        assertThat(update(id, edit)).isEqualTo(id);
        assertThat(number("SELECT after_run_id FROM monitor_trigger")).isEqualTo(10);
        assertThat(number("SELECT after_run_id FROM monitor_subscription WHERE destination='NOTIFY:inapp'")).isEqualTo(11);
        assertThat(number("SELECT incident_id FROM monitor_subscription WHERE id=? AND enabled=FALSE", first)).isEqualTo(first);
        assertThat(number("SELECT binding_revision FROM monitor_subscription WHERE id=?", first)).isOne();
        assertThat(number("SELECT id FROM ai_ops_incident WHERE status='RETIRED'")).isEqualTo(second);
        assertThat(number("SELECT id FROM ai_ops_incident WHERE status='FIRING'")).isEqualTo(first);
        assertThat(number("SELECT hit_count FROM monitor_trigger WHERE firing=TRUE")).isEqualTo(3);
        update(id, input("add", 2L, 400, List.of(5L, 6L)));
        assertThat(subscription(6)).isEqualTo(second);
        assertThat(number("SELECT binding_revision FROM monitor_subscription WHERE id=?", second)).isEqualTo(2);
        update(id, input("new-condition", 3L, 500, List.of(5L, 6L)));
        assertThat(number("SELECT episode FROM monitor_trigger WHERE firing=FALSE AND hit_count=0 AND after_run_id=11"))
                .isEqualTo(8);
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE incident_id IS NOT NULL")).isZero();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_incident WHERE status='RETIRED'")).isEqualTo(2);
        assertThat(number("SELECT id FROM monitor_subscription WHERE enabled=FALSE AND retired=FALSE")).isEqualTo(first);
    }

    @Test
    void pendingEvaluationAndOutboxProtectDestructiveChangesButNotIndependentSwitches() {
        long id = create(input("one", null, 400, List.of(5L, 6L)));
        run(12);
        jdbc.update("UPDATE monitor_probe_run SET evaluation_state='FAILED'");
        assertThatThrownBy(() -> update(id, input("change", 1L, 500, List.of(5L, 6L))))
                .hasMessage("MONITOR_EVALUATION_PENDING");
        assertThatThrownBy(() -> tx.execute(s -> api.delete(id, 1, USER))).hasMessage("MONITOR_EVALUATION_PENDING");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> commands.enabled(OWNER, id, 1, false)))
                .hasMessage("MONITOR_EVALUATION_PENDING");
        long other = subscription(6);
        tx.executeWithoutResult(s -> commands.subscriptionEnabled(OWNER, other, 1, false));
        assertThat(number("SELECT version FROM monitor_trigger WHERE enabled=TRUE")).isOne();
        assertThat(number("SELECT version FROM monitor_subscription WHERE id=? AND enabled=FALSE", other)).isEqualTo(2);
        jdbc.update("UPDATE monitor_probe_run SET evaluation_state='DONE'");
        tx.executeWithoutResult(s -> commands.enabled(OWNER, id, 1, false));
        run(13);
        tx.executeWithoutResult(s -> commands.enabled(OWNER, id, 2, true));
        assertThat(number("SELECT after_run_id FROM monitor_trigger")).isEqualTo(13);
        jdbc.update("""
                INSERT INTO monitor_delivery(subscription_id,subscription_version,binding_revision,trigger_version,
                    episode,run_id,edge,payload_json,available_at) VALUES(?,1,1,1,2,12,'FIRING','{}',NOW(6))
                """, subscription(5));
        assertThatThrownBy(() -> update(id, input("change", 3L, 500, List.of(5L, 6L))))
                .hasMessage("MONITOR_DELIVERY_PENDING");
        update(id, input("other", 3L, 400, List.of(5L)));
        assertThat(number("SELECT version FROM monitor_subscription WHERE plan_id=5")).isOne();
        assertThatThrownBy(() -> tx.execute(s -> api.delete(id, 4, USER))).hasMessage("MONITOR_DELIVERY_PENDING");
        jdbc.update("UPDATE monitor_delivery SET status='DONE'");
        tx.executeWithoutResult(s -> api.delete(id, 4, USER));
        tx.executeWithoutResult(s -> api.delete(id, 4, USER));
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE retired=FALSE")).isZero();
    }

    @Test
    void planWakeFencesAlreadyStartedRunsForBothConsumersAndDeleteDetachesOnlyThatPlan() {
        long id = create(input("one", null, 400, List.of(5L, 6L), "inapp"));
        firing(id);
        jdbc.update("INSERT INTO ai_ops_signal_state(plan_id,probe_id,plan_version) VALUES(5,1,1)");
        run(20);
        tx.executeWithoutResult(s -> commands.wake(OWNER, 5, 1, false));
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> commands.wake(OWNER, 5, 1, true)))
                .hasMessage("MONITOR_WAKE_CHANGED");
        run(21);
        tx.executeWithoutResult(s -> commands.wake(OWNER, 5, 2, true));
        assertThat(number("SELECT after_run_id FROM ai_ops_signal_state")).isEqualTo(21);
        assertThat(number("SELECT after_run_id FROM monitor_subscription WHERE plan_id=5 AND binding_revision=1")).isEqualTo(21);
        assertThat(number("SELECT after_run_id FROM monitor_subscription WHERE plan_id=6")).isZero();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_incident WHERE status='FIRING'")).isEqualTo(2);
        tx.executeWithoutResult(s -> plans.delete(5));
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE retired=FALSE")).isEqualTo(2);
        assertThat(number("SELECT plan_id FROM ai_ops_incident WHERE status='FIRING'")).isEqualTo(6);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE AND retired_at IS NULL")).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE retired=FALSE AND firing=TRUE")).isOne();
    }

    @Test
    void wakePauseCancelsAndRearmsALegacyOnlySourceWithoutWaitingForTheWorker() {
        var selection = new AiOpsModels.PlanInput("link", "Investigate", null, List.of(), List.of(1L),
                true, false, List.of(), null, null, List.of(), List.of(), false);
        long plan = tx.execute(s -> plans.create(OWNER, selection)).id();
        var incidents = new AiOpsIncidents(store, targets, new AiOpsIncidentContext(store, targets), new AiOpsFaultGroups(store));
        var now = LocalDateTime.now();
        var metrics = Map.of("status_code", new Metric("status_code", 503d, "code"));
        tx.executeWithoutResult(s -> incidents.observe(new MonitorObservation(1, 0, 10, "HTTP",
                "https://example.test", null, null, now, null, metrics)));
        var pending = incidents.list(plan, null, 10).get(0);
        assertThat(pending.start().status()).isEqualTo("PENDING");
        tx.executeWithoutResult(s -> commands.wake(OWNER, plan, 1, false));
        assertThat(incidents.detail(pending.id()).start().status()).isEqualTo("CANCELLED");
        tx.executeWithoutResult(s -> commands.wake(OWNER, plan, 2, true));
        assertThat(incidents.detail(pending.id()).start().status()).isEqualTo("CANCELLED");
        tx.executeWithoutResult(s -> incidents.observe(new MonitorObservation(1, 0, 11, "HTTP",
                "https://example.test", null, null, now.plusSeconds(1), null, metrics)));
        var resumed = incidents.detail(pending.id());
        assertThat(resumed.start().status()).isEqualTo("PENDING");
        assertThat(resumed.sessionId()).isEqualTo(pending.sessionId());
        assertThat(resumed.latest().runId()).isEqualTo(11);
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start")).isOne();
    }

    @Test
    void automaticSetupIsBoundToOneWakeVersionAndAnExplicitRunStillWorksWhilePaused() {
        long plan = tx.execute(s -> plans.create(OWNER, plan(true, true))).id();
        var automatic = store.latestConfiguration(plan).orElseThrow();
        assertThat(automatic.configurationAllowed(store.plan(plan, false))).isTrue();
        tx.executeWithoutResult(s -> commands.wake(OWNER, plan, 1, false));
        assertThat(automatic.configurationAllowed(store.plan(plan, false))).isFalse();
        var manual = tx.execute(s -> plans.run(plan, OWNER, null));
        assertThat(manual.sessionId()).isNotEqualTo(automatic.sessionId());
        assertThat(store.start(manual.sessionId()).orElseThrow().configurationAllowed(store.plan(plan, false))).isTrue();
        assertThat(tx.execute(s -> plans.run(plan, OWNER, null)).sessionId()).isEqualTo(manual.sessionId());

        tx.executeWithoutResult(s -> plans.update(OWNER, plan, plan(false, true)));
        tx.executeWithoutResult(s -> plans.update(OWNER, plan, plan(true, true)));
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start")).isEqualTo(2);
        tx.executeWithoutResult(s -> commands.wake(OWNER, plan, 2, true));
        assertThat(automatic.configurationAllowed(store.plan(plan, false))).isFalse();
        tx.executeWithoutResult(s -> plans.update(OWNER, plan, plan(false, true)));
        tx.executeWithoutResult(s -> plans.update(OWNER, plan, plan(true, true)));
        var fresh = store.latestConfiguration(plan).orElseThrow();
        assertThat(fresh.sessionId()).isNotEqualTo(manual.sessionId());
        assertThat(fresh.configurationAllowed(store.plan(plan, false))).isTrue();
        tx.executeWithoutResult(s -> commands.wake(OWNER, plan, 3, false));
        assertThat(fresh.configurationAllowed(store.plan(plan, false))).isFalse();
    }

    @Test
    void toggleCannotAdmitAnOldQueuedDeliveryEvenIfTheRawRowsWereTrimmed() {
        long id = create(input("one", null, 400, List.of(5L, 6L)));
        jdbc.update("UPDATE monitor_trigger SET last_run_id=28,episode=4,firing=TRUE");
        jdbc.update("""
                INSERT INTO monitor_delivery(subscription_id,subscription_version,binding_revision,trigger_version,
                    episode,run_id,edge,payload_json,available_at) VALUES(?,1,1,1,4,28,'FIRING','{}',NOW(6))
                """, subscription(5));
        tx.executeWithoutResult(s -> commands.enabled(OWNER, id, 1, false));
        tx.executeWithoutResult(s -> commands.enabled(OWNER, id, 2, true));
        tx.executeWithoutResult(s -> commands.wake(OWNER, 5, 1, false));
        assertThat(number("SELECT after_run_id FROM monitor_trigger WHERE episode=4 AND firing=TRUE")).isEqualTo(28);
        assertThat(number("SELECT after_run_id FROM monitor_subscription WHERE plan_id=5")).isEqualTo(28);
        assertThat(number("SELECT after_run_id FROM monitor_subscription WHERE plan_id=6")).isZero();
    }

    @Test
    void legacyPlanAttachmentRequiresTheOwnerAndStartsBeyondTheCurrentRun() {
        run(26);
        var selection = new AiOpsModels.PlanInput("link", "Investigate", null, List.of(), List.of(1L),
                true, false, List.of(), null, null, List.of(), List.of(), false);
        assertThatThrownBy(() -> tx.execute(s -> plans.create(42, selection))).hasMessage("AI_OPS_NETWORK_PROBE_NOT_FOUND");
        var linked = tx.execute(s -> plans.create(OWNER, selection));
        assertThat(number("SELECT after_run_id FROM ai_ops_signal_state WHERE plan_id=?", linked.id())).isEqualTo(26);
        assertThatThrownBy(() -> create(input("duplicate", null, 400, List.of(linked.id()))))
                .hasMessage("MONITOR_LEGACY_DESTINATION");
        create(input("other", null, 400, List.of(6L)));
        assertThatThrownBy(() -> tx.execute(s -> plans.update(OWNER, 6, selection)))
                .hasMessage("AI_OPS_NETWORK_PROBE_NOT_FOUND");
        tx.executeWithoutResult(s -> commands.subscriptionEnabled(OWNER, subscription(6), 1, false));
        assertThatThrownBy(() -> tx.execute(s -> plans.update(OWNER, 6, selection)))
                .hasMessage("AI_OPS_NETWORK_PROBE_NOT_FOUND");
        assertThat(number("SELECT COUNT(*) FROM ai_ops_network_probe WHERE plan_id=6")).isZero();
    }

    @Test
    void planDisableRetiresOnlyItsEpisodeAndDoesNotEnableManuallyDisabledDestinationsOnResume() {
        long id = create(input("one", null, 400, List.of(5L, 6L)));
        firing(id);
        long first = subscription(5);
        tx.executeWithoutResult(s -> commands.subscriptionEnabled(OWNER, first, 1, false));
        tx.executeWithoutResult(s -> plans.update(OWNER, 5, plan(false)));
        run(33);
        tx.executeWithoutResult(s -> plans.update(OWNER, 5, plan(true)));
        assertThat(number("SELECT after_run_id FROM monitor_subscription WHERE id=? AND enabled=FALSE", first)).isEqualTo(33);
        assertThat(number("SELECT binding_revision FROM monitor_subscription WHERE id=?", first)).isEqualTo(2);
        assertThat(number("SELECT plan_id FROM ai_ops_incident WHERE status='FIRING'")).isEqualTo(6);
        assertThat(number("SELECT COUNT(*) FROM ai_ops_start")).isZero();
    }

    @Test
    void shellRequiresExactConsentDeclaredMetricAndLiveIdentityEvenForNotifications() {
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('node','host','192.0.2.3',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('node',4,1)");
        jdbc.update("""
                UPDATE monitor_probe SET kind='SHELL',target_agent_id='node',target_generation=4,collection_revision=8,
                    result_contract_json='{"metrics":[{"key":"status_code","unit":"code"}]}' WHERE id=1
                """);
        assertThatThrownBy(() -> create(input("missing", null, 400, List.of(), "inapp")))
                .hasMessage("MONITOR_SHELL_NOT_AUTHORIZED");
        var shell = new Input("grant", 0, null, "codes", "status_code", "GT", 80, 1, null, 1,
                true, List.of(), List.of("inapp"), true);
        assertThatThrownBy(() -> create(new Input("wrong", 0, null, "codes", "other", "GT", 80, 1, null, 1,
                true, List.of(), List.of("inapp"), true))).hasMessage("MONITOR_METRIC_INVALID");
        long id = create(shell);
        assertThat(number("SELECT consume_shell_version FROM monitor_probe WHERE id=1")).isEqualTo(8);
        assertThatThrownBy(() -> create(input("scope", null, 400, List.of(5L)))).hasMessage("MONITOR_TARGET_OUT_OF_SCOPE");
        jdbc.update("UPDATE host_identity SET generation=5 WHERE agent_id='node'");
        assertThatThrownBy(() -> create(input("stale", null, 400, List.of(), "mail"))).hasMessage("MONITOR_TARGET_CHANGED");
        tx.executeWithoutResult(s -> commands.withdrawShell(OWNER, 1, 0));
        assertThat(number("SELECT COUNT(consume_shell_version) FROM monitor_probe WHERE id=1")).isZero();
        assertThat(number("SELECT binding_revision FROM monitor_subscription WHERE trigger_id=?", id)).isEqualTo(2);
        assertThatThrownBy(() -> create(input("old", null, 400, List.of(), "mail"))).hasMessage("MONITOR_PROBE_CHANGED");
    }

    @Test
    void withdrawalFencesEveryShellConsumerAndCannotBeUndoneByReplayingAnEarlierGrant() {
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('node','host','192.0.2.3',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('node',4,1)");
        jdbc.update("""
                UPDATE monitor_probe SET kind='SHELL',target='node',target_agent_id='node',target_generation=4,
                    collection_revision=8 WHERE id=1
                """);
        var grant = new Input("grant", 0, null, "scalar", "value", "GT", 80, 2, null, 1,
                true, List.of(), List.of("inapp"), true);
        long id = create(grant);
        create(new Input("second", 0, null, "scalar", "value", "GT", 90, 2, null, 1,
                true, List.of(), List.of("mail"), null));
        jdbc.update("UPDATE monitor_trigger SET hit_count=1");
        run(42);
        update(id, new Input("withdraw", 0, 1L, "scalar", "value", "GT", 80, 2, null, 1,
                true, List.of(), List.of("inapp"), false));
        assertThat(create(grant)).isEqualTo(id);
        assertThat(number("SELECT COUNT(consume_shell_version) FROM monitor_probe WHERE id=1")).isZero();
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE hit_count=0 AND after_run_id=42")).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription_change WHERE action='SHELL_REVOKED'")).isEqualTo(2);
        run(43);
        update(id, new Input("regrant", 1, 2L, "scalar", "value", "GT", 80, 2, null, 1,
                true, List.of(), List.of("inapp"), true));
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE after_run_id=43 AND enabled=TRUE")).isEqualTo(2);
        assertThat(number("SELECT consume_shell_version FROM monitor_probe WHERE id=1")).isEqualTo(8);
    }

    @Test
    void implicitLegacyAdoptionHiddenReplacementAndInactiveActorsAreRejected() {
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(5,1,1,TRUE)");
        jdbc.update("UPDATE monitor_probe SET alert_json='{\"notifyChannels\":[\"WeCom\"]}' WHERE id=1");
        assertThatThrownBy(() -> create(input("plan", null, 400, List.of(5L)))).hasMessage("MONITOR_LEGACY_DESTINATION");
        assertThatThrownBy(() -> create(input("alert", null, 400, List.of(), "wechat-work")))
                .hasMessage("MONITOR_LEGACY_DESTINATION");
        assertThatThrownBy(() -> create(input("foreign", null, 400, List.of(7L)))).hasMessage("AI_OPS_PLAN_NOT_FOUND");
        long id = create(input("distinct", null, 400, List.of(6L)));
        jdbc.update("UPDATE monitor_subscription SET plan_id=7,destination='PLAN:7'");
        assertThatThrownBy(() -> update(id, input("overwrite", 1L, 400, List.of(6L)))).hasMessage("AI_OPS_PLAN_NOT_FOUND");
        assertThat(number("SELECT plan_id FROM monitor_subscription WHERE retired=FALSE")).isEqualTo(7);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> plans.update(42, 5, plan(false)))).hasMessage("ACCESS_DENIED");
        when(targets.actorActive(OWNER)).thenReturn(false);
        assertThatThrownBy(() -> create(input("inactive", null, 400, List.of(6L)))).hasMessage("ACCESS_DENIED");
    }

    @Test
    void compatibilityRoutesAreOwnerScopedAndRetirementChecksAllReferencesEvenAfterPreview() {
        var service = mock(MonitorProbeService.class);
        var controller = new MonitorController(service, null, access);
        assertThat(controller.summary(USER).getData().total()).isOne();
        assertThat(controller.probes(USER).getData()).extracting(p -> p.getId()).containsExactly(1L);
        assertThatThrownBy(() -> controller.run(1L, OTHER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.delete(1L, OTHER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.update(1L, null, OTHER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.updateProbeRetention(1L, null, OTHER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.runs(1L, 1, OTHER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.series(1L, null, null, null, OTHER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.trends(1L, null, null, null, OTHER)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(service);
        var preview = access.impact(OWNER, 1);
        assertThat(preview.canRetire()).isTrue();
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(7,1,1,TRUE)");
        var hidden = access.impact(OWNER, 1);
        assertThat(hidden.canRetire()).isFalse();
        assertThat(hidden.planCount()).isZero();
        assertThatThrownBy(() -> controller.delete(1L, USER)).hasMessage("MONITOR_IMPACT_CHANGED");
        jdbc.update("UPDATE ai_ops_network_probe SET linked=FALSE,link_version=2");
        assertThatThrownBy(() -> access.retire(OWNER, 1, preview.token())).hasMessage("MONITOR_IMPACT_CHANGED");
        run(17);
        assertThat(access.impact(OWNER, 1).canRetire()).isFalse();
        jdbc.update("UPDATE monitor_probe_run SET status='UNKNOWN',dispatch_state='UNKNOWN'");
        assertThat(access.impact(OWNER, 1).canRetire()).isFalse();
        jdbc.update("UPDATE monitor_probe_run SET dispatch_state='SETTLED'");
        var confirmation = new MonitorTriggerController.Confirmation(access.impact(OWNER, 1).token());
        tx.executeWithoutResult(s -> api.retire(1, confirmation, USER));
        tx.executeWithoutResult(s -> api.retire(1, confirmation, USER));
        assertThat(controller.probes(USER).getData()).isEmpty();
        assertThat(number("SELECT id FROM monitor_probe WHERE enabled=FALSE AND retired_at IS NOT NULL")).isOne();
        assertThat(number("SELECT id FROM monitor_probe_run")).isEqualTo(17);
    }

    private AiOpsModels.PlanInput plan(boolean enabled) {
        return plan(enabled, false);
    }

    private AiOpsModels.PlanInput plan(boolean enabled, boolean automatic) {
        return new AiOpsModels.PlanInput("plan", "Investigate", null, List.of(), List.of(), enabled,
                false, List.of(), null, null, List.of(), List.of("https://example.test"), automatic);
    }

    private Input input(String key, Long version, double threshold, List<Long> plans, String... channels) {
        return new Input(key, 0, version, key, "status_code", "GTE", threshold, 3, null, 1, true,
                plans, List.of(channels), null);
    }

    private long create(Input input) {
        return tx.execute(s -> api.create(1, input, USER).getData());
    }

    private long update(long id, Input input) {
        return tx.execute(s -> api.update(id, input, USER).getData());
    }

    private long number(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private long subscription(long plan) {
        return number("SELECT id FROM monitor_subscription WHERE plan_id=? AND retired=FALSE", plan);
    }

    private void run(long id) {
        jdbc.update("INSERT INTO monitor_probe_run(id,probe_id,probe_version,status) VALUES(?,1,0,'RUNNING')", id);
    }

    private void firing(long id) {
        jdbc.update("UPDATE monitor_trigger SET firing=TRUE,episode=8,hit_count=3 WHERE id=?", id);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at,subscription_id,subscription_version,
                    binding_revision,trigger_id,trigger_version,trigger_episode)
                SELECT id,plan_id,1,0,1,41,'target','FIRING',CONCAT('session-',id),'{}','{}','{}',NOW(6),NOW(6),
                    id,version,binding_revision,trigger_id,1,8 FROM monitor_subscription WHERE plan_id IS NOT NULL
                """);
        jdbc.update("UPDATE monitor_subscription SET incident_id=id,last_episode=8 WHERE plan_id IS NOT NULL");
    }
}
