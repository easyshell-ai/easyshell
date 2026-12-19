package com.easyshell.server.ai.ops;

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

import java.util.List;
import java.util.Map;

import static com.easyshell.server.ai.ops.MonitorTriggerCommands.Input;
import static com.easyshell.server.ai.ops.MonitorTriggerController.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MonitorPlanLifecycleTest {
    private static final ActiveUser OWNER = new ActiveUser(11L, "owner");
    private static final ActiveUser OTHER = new ActiveUser(22L, "other");
    private final AiOpsTargets targets = mock(AiOpsTargets.class);
    private TransactionTemplate tx;
    private JdbcTemplate jdbc;
    private AiOpsStore store;
    private AiOpsPlans plans;
    private MonitorPlanController lifecycle;
    private MonitorTriggerController api;

    @BeforeEach
    void setup() {
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        jdbc = new JdbcTemplate(data);
        store = new AiOpsStore(jdbc, new ObjectMapper().findAndRegisterModules());
        when(targets.actorActive(11)).thenReturn(true);
        when(targets.actorActive(22)).thenReturn(true);
        var access = new MonitorProbeAccess(new MonitorProjectionQueries(store), store, targets);
        plans = new AiOpsPlans(store, targets, null, null, mock(AiOpsRuleReconciler.class), null, null, null, null);
        lifecycle = new MonitorPlanController(new MonitorPlanLifecycle(store, targets, plans, access));
        api = new MonitorTriggerController(new MonitorTriggerCommands(store, targets), access);
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,version)
                VALUES(1,'one','HTTP','https://example.test',60,5,11,0),
                      (2,'two','HTTP','https://other.test',60,5,11,0)
                """);
        for (long id : List.of(5L, 6L, 7L)) {
            jdbc.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(?,?,1,'plan',?,TRUE)",
                    id, id == 7 ? 22 : 11, store.json(plan(true, "https://example.test")));
        }
    }

    @Test
    void scopedCopyPreservesSiblingIncidentDisabledDestinationAndOriginalEvidence() {
        long trigger = create(1, "shared", 5L, 6L);
        long selected = sub(trigger, 5);
        long sibling = sub(trigger, 6);
        tx.execute(s -> api.subscriptionEnabled(selected, new Toggle(1, false), OWNER));
        jdbc.update("UPDATE monitor_trigger SET firing=TRUE,episode=3,last_run_id=14,member_state_json='old'");
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at,subscription_id,subscription_version,
                    binding_revision,trigger_id,trigger_version,trigger_episode)
                SELECT id,plan_id,1,0,1,11,'target','FIRING',CONCAT('event-',id),'{}','{}','{}',NOW(6),NOW(6),
                    id,version,binding_revision,trigger_id,1,3 FROM monitor_subscription
                """);
        jdbc.update("UPDATE monitor_subscription SET incident_id=id,last_episode=3");
        var edit = new Condition(2, input("copy", 1L, 500, 5L));
        assertThatThrownBy(() -> tx.execute(s -> api.condition(selected, edit, OTHER))).hasMessage("AI_OPS_PLAN_NOT_FOUND");
        assertThatThrownBy(() -> tx.execute(s -> api.condition(selected, new Condition(2, input("extra", 1L, 500, 6L)), OWNER)))
                .hasMessage("MONITOR_DESTINATIONS_INVALID");
        assertThatThrownBy(() -> tx.execute(s -> api.condition(selected, new Condition(1, edit.condition()), OWNER)))
                .hasMessage("MONITOR_SUBSCRIPTION_CHANGED");
        long copy = tx.execute(s -> api.condition(selected, edit, OWNER).getData());
        assertThat(copy).isNotEqualTo(trigger);
        assertThat(tx.execute(s -> api.condition(selected, edit, OWNER)).getData()).isEqualTo(copy);
        assertThatThrownBy(() -> tx.execute(s -> api.condition(selected, new Condition(2, input("copy", 1L, 501, 5L)), OWNER)))
                .hasMessage("MONITOR_REQUEST_KEY_CONFLICT");
        assertThat(number("SELECT id FROM ai_ops_incident WHERE status='RETIRED'")).isEqualTo(selected);
        assertThat(number("SELECT id FROM ai_ops_incident WHERE status='FIRING'")).isEqualTo(sibling);
        assertThat(number("SELECT incident_id FROM monitor_subscription WHERE id=? AND version=1", sibling)).isEqualTo(sibling);
        assertThat(number("SELECT version FROM monitor_trigger WHERE id=? AND firing=TRUE AND member_state_json='old'", trigger))
                .isEqualTo(2);
        assertThat(number("SELECT after_run_id FROM monitor_trigger WHERE id=? AND threshold=500 AND episode=0", copy)).isEqualTo(14);
        long moved = sub(copy, 5);
        assertThat(number("SELECT after_run_id FROM monitor_subscription WHERE id=? AND enabled=FALSE", moved)).isEqualTo(14);
        jdbc.update("UPDATE monitor_trigger SET member_state_json='old' WHERE id=?", copy);
        var privateEdit = new Condition(1, input("private", 1L, 450, 5L));
        assertThat(tx.execute(s -> api.condition(moved, privateEdit, OWNER)).getData()).isEqualTo(copy);
        assertThat(number("SELECT binding_revision FROM monitor_subscription WHERE id=? AND enabled=FALSE", moved)).isEqualTo(2);
        assertThat(number("SELECT version FROM monitor_trigger WHERE id=? AND member_state_json IS NULL", copy)).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger")).isEqualTo(2);
    }

    @Test
    void detachRequiresOwnerAndDrainedEvidenceAndNeverChangesTheNotification() {
        long trigger = tx.execute(s -> api.create(1, new Input("alert", 0, null, "alert", "status_code", "GT",
                400, 1, null, 1, true, List.of(5L), List.of("inapp"), null), OWNER).getData());
        long selected = sub(trigger, 5);
        long notification = number("SELECT id FROM monitor_subscription WHERE plan_id IS NULL");
        assertThatThrownBy(() -> tx.execute(s -> api.detach(notification, new Detach(1), OWNER))).hasMessage("MONITOR_TRIGGER_NOT_FOUND");
        assertThatThrownBy(() -> tx.execute(s -> api.detach(selected, new Detach(1), OTHER))).hasMessage("AI_OPS_PLAN_NOT_FOUND");
        jdbc.update("""
                INSERT INTO monitor_delivery(subscription_id,subscription_version,binding_revision,trigger_version,
                    episode,run_id,edge,payload_json,available_at) VALUES(?,1,1,1,1,1,'FIRING','{}',NOW(6))
                """, selected);
        assertThatThrownBy(() -> tx.execute(s -> api.detach(selected, new Detach(1), OWNER))).hasMessage("MONITOR_DELIVERY_PENDING");
        jdbc.update("UPDATE monitor_delivery SET status='DONE'");
        tx.execute(s -> api.detach(selected, new Detach(1), OWNER));
        tx.execute(s -> api.detach(selected, new Detach(1), OWNER));
        assertThat(number("SELECT id FROM monitor_subscription WHERE retired=FALSE AND version=1")).isEqualTo(notification);
        assertThat(number("SELECT version FROM monitor_trigger WHERE enabled=TRUE AND retired=FALSE")).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription_change WHERE action='DETACH' AND actor_id=11")).isOne();
        assertThatThrownBy(() -> tx.execute(s -> api.update(trigger, input("stale", 1L, 400, 5L), OWNER)))
                .hasMessage("MONITOR_TRIGGER_CHANGED");
    }

    @Test
    void wakeRestoresOnlyItsOwnUnchangedSuppressionEvenAfterExplicitOffWhileAlreadyOff() {
        long resume = create(1, "resume", 5L);
        long override = create(1, "override", 5L);
        long off = create(1, "off", 5L);
        long shared = create(1, "shared", 5L, 6L);
        tx.execute(s -> api.subscriptionEnabled(sub(shared, 6), new Toggle(1, false), OWNER));
        tx.execute(s -> api.enabled(off, new Toggle(1, false), OWNER));
        jdbc.update("UPDATE monitor_trigger SET hit_count=1,last_run_id=19 WHERE enabled=TRUE");
        tx.execute(s -> api.wake(5, new Toggle(1, false, true), OWNER));
        assertThat(number("SELECT id FROM monitor_trigger WHERE enabled=TRUE AND hit_count=1")).isEqualTo(shared);
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE enabled=FALSE AND hit_count=0")).isEqualTo(3);
        assertThat(number("SELECT after_run_id FROM monitor_trigger WHERE id=?", resume)).isEqualTo(19);
        tx.execute(s -> api.enabled(override, new Toggle(2, false), OWNER));
        jdbc.update("INSERT INTO monitor_probe_run(id,probe_id,probe_version,status) VALUES(20,1,0,'RUNNING')");
        tx.execute(s -> api.wake(5, new Toggle(2, true), OWNER));
        assertThat(number("SELECT after_run_id FROM monitor_trigger WHERE id=? AND version=3 AND enabled=TRUE", resume)).isEqualTo(20);
        assertThat(jdbc.queryForList("SELECT id FROM monitor_trigger WHERE enabled=FALSE", Long.class))
                .containsExactlyInAnyOrder(off, override);
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger_change WHERE action='WAKE_RESTORE'")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE plan_id=5 AND version=1 AND enabled=TRUE")).isEqualTo(4);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE")).isEqualTo(2);
    }

    @Test
    void cascadeRechecksHiddenAndTransientReferencesAndKeepsSharedProbeAndHistory() {
        long exclusive = create(1, "one", 5L);
        long shared = create(2, "two", 5L, 6L);
        var preview = impact();
        assertThat(preview.subscriptions()).isEqualTo(2);
        assertThat(preview.exclusiveRules()).isOne();
        assertThat(preview.exclusiveProbes()).isOne();
        assertThat(preview.sharedProbes()).isOne();
        assertThatThrownBy(() -> tx.execute(s -> lifecycle.impact(5, OTHER))).hasMessage("AI_OPS_PLAN_NOT_FOUND");
        assertThatThrownBy(() -> retire(preview, false, true)).hasMessage("MONITOR_RETIRE_SCOPE_INVALID");
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(7,1,1,TRUE)");
        assertThat(impact().exclusiveProbes()).isZero();
        assertThatThrownBy(() -> retire(preview, true, true)).hasMessage("MONITOR_IMPACT_CHANGED");
        jdbc.update("UPDATE ai_ops_network_probe SET linked=FALSE,link_version=2");
        assertThatThrownBy(() -> retire(preview, true, true)).hasMessage("MONITOR_IMPACT_CHANGED");
        var fresh = impact();
        jdbc.update("INSERT INTO monitor_probe_run(id,probe_id,probe_version,status,dispatch_state) VALUES(91,1,0,'UNKNOWN','UNKNOWN')");
        assertThatThrownBy(() -> retire(fresh, true, true)).hasMessage("MONITOR_IMPACT_CHANGED");
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE retired=TRUE")).isZero();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_plan WHERE deleted=TRUE")).isZero();
        jdbc.update("UPDATE monitor_probe_run SET dispatch_state='SETTLED'");
        retire(fresh, true, true);
        retire(fresh, true, true);
        assertThatThrownBy(() -> retire(fresh, true, false)).hasMessage("MONITOR_IMPACT_CHANGED");
        assertThat(number("SELECT id FROM monitor_trigger WHERE retired=TRUE")).isEqualTo(exclusive);
        assertThat(number("SELECT trigger_id FROM monitor_subscription WHERE retired=FALSE AND plan_id=6")).isEqualTo(shared);
        assertThat(number("SELECT id FROM monitor_probe WHERE enabled=FALSE AND retired_at IS NOT NULL")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe_run WHERE id=91")).isOne();
        assertThat(number("SELECT COUNT(*) FROM audit_log WHERE action='MONITOR_PLAN_RETIRE' AND user_id=11")).isOne();
    }

    @Test
    void batchRemovalRechecksEveryOwnerRevisionAndSharedEdgeBeforeAnyDeletion() {
        create(1, "shared", 5L, 6L);
        var a = new AiOpsModels.PlanRevision(5, 1, 1, 0);
        var b = new AiOpsModels.PlanRevision(6, 1, 1, 0);
        var selection = List.of(b, a);
        var preview = tx.execute(s -> lifecycle.preview(selection, OWNER).getData());
        assertThat(preview.subscriptions()).isEqualTo(2);
        assertThat(preview.sharedProbes()).isOne();
        var command = new MonitorPlanController.BatchRetirement(selection, preview.token());
        assertThatThrownBy(() -> tx.execute(s -> lifecycle.retireBatch(command, OTHER))).hasMessage("ACCESS_DENIED");
        assertThatThrownBy(() -> tx.execute(s -> lifecycle.preview(List.of(a, a), OWNER)))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        jdbc.update("UPDATE ai_ops_plan SET wake_version=2 WHERE id=6");
        assertThatThrownBy(() -> tx.execute(s -> lifecycle.retireBatch(command, OWNER))).hasMessage("AI_OPS_PLAN_CHANGED");
        jdbc.update("UPDATE ai_ops_plan SET wake_version=1 WHERE id=6");
        create(2, "late", 6L);
        assertThatThrownBy(() -> tx.execute(s -> lifecycle.retireBatch(command, OWNER))).hasMessage("MONITOR_IMPACT_CHANGED");
        assertThat(number("SELECT COUNT(*) FROM ai_ops_plan WHERE deleted=TRUE")).isZero();
        var fresh = tx.execute(s -> lifecycle.preview(List.of(a, b), OWNER).getData());
        var confirmed = new MonitorPlanController.BatchRetirement(selection, fresh.token());
        tx.execute(s -> lifecycle.retireBatch(confirmed, OWNER));
        assertThatThrownBy(() -> tx.execute(s -> lifecycle.retireBatch(confirmed, OWNER))).hasMessage("AI_OPS_PLAN_NOT_FOUND");
        assertThat(number("SELECT COUNT(*) FROM ai_ops_plan WHERE deleted=TRUE")).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE retired=FALSE")).isZero();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE")).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM audit_log WHERE action='MONITOR_PLAN_RETIRE'")).isEqualTo(2);
    }

    @Test
    void defaultPlanRemovalLeavesItsConditionAndAnIndependentAlertIntact() {
        create(1, "solo", 5L);
        jdbc.update("UPDATE monitor_probe SET alert_json='{}' WHERE id=1");
        tx.execute(s -> api.wake(5, new Toggle(1, false, true), OWNER));
        var preview = impact();
        assertThat(preview.sharedProbes()).isOne();
        retire(preview, false, false);
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE enabled=TRUE AND retired=FALSE")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE AND alert_json='{}'")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE retired=TRUE")).isOne();
    }

    @Test
    void privateCollectorCannotKeepRunningOrLoseManagedIdentityAndTheExternalLinkOnlyDetaches() {
        jdbc.update("UPDATE monitor_probe SET managed=TRUE,kind='SHELL',next_run_at=NOW(6) WHERE id=1");
        jdbc.update("""
                INSERT INTO ai_ops_rule(id,plan_id,version,probe_revision,definition_json,enabled,locked)
                VALUES(77,5,4,2,'{"name":"cpu","collector":"cpu"}',TRUE,TRUE)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_rule_instance(rule_id,plan_id,agent_id,generation,probe_id,rule_version,status)
                VALUES(77,5,'host',4,1,2,'ACTIVE')
                """);
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(5,2,1,TRUE)");
        var preview = impact();
        assertThat(preview.exclusiveRules()).isOne();
        assertThat(preview.exclusiveProbes()).isOne();
        assertThat(preview.sharedProbes()).isOne();
        retire(preview, true, false);
        assertThat(number("SELECT id FROM monitor_probe WHERE enabled=FALSE AND managed=TRUE AND next_run_at IS NULL")).isOne();
        assertThat(number("SELECT id FROM monitor_probe WHERE enabled=TRUE AND retired_at IS NULL")).isEqualTo(2);
        assertThat(number("SELECT link_version FROM ai_ops_network_probe WHERE linked=FALSE")).isEqualTo(2);
        assertThat(number("SELECT version FROM ai_ops_rule WHERE deleted=TRUE AND locked=TRUE")).isEqualTo(5);
        assertThat(number("SELECT version FROM ai_ops_rule_change WHERE actor_id=11 AND reason='PLAN_DELETED'")).isEqualTo(5);
    }

    @Test
    void staleAiGrantBlocksActivationButNotDetachOrAnExplicitOwnerBind() {
        long rule = create(1, "agent", 5L);
        long ai = sub(rule, 5);
        grant(ai);
        tx.execute(s -> api.subscriptionEnabled(ai, new Toggle(1, false), OWNER));
        tx.execute(s -> api.subscriptionEnabled(ai, new Toggle(2, true), OWNER));
        tx.execute(s -> api.subscriptionEnabled(ai, new Toggle(3, false), OWNER));
        jdbc.update("UPDATE monitor_probe SET enabled=FALSE,version=version+1 WHERE id=1");
        jdbc.update("UPDATE monitor_probe SET enabled=TRUE,version=version+1 WHERE id=1");
        assertThatThrownBy(() -> tx.execute(s -> api.subscriptionEnabled(ai, new Toggle(4, true), OWNER)))
                .hasMessage("MONITOR_TARGET_OUT_OF_SCOPE");
        tx.execute(s -> api.detach(ai, new Detach(4), OWNER));
        var manual = new Input("owner", 2, 2L, "owner", "status_code", "GTE", 400, 2, null, 1, true,
                List.of(5L), List.of(), null);
        tx.execute(s -> api.update(rule, manual, OWNER));
        assertThat(number("SELECT binding_revision FROM monitor_subscription WHERE id=? AND retired=FALSE AND enabled=TRUE", ai))
                .isEqualTo(2);
        tx.execute(s -> plans.update(11, 5, plan(true, "https://other.test")));
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE retired=FALSE")).isOne();
    }

    @Test
    void removingEndpointOnDisabledPlanDetachesOnlyTheAiGrantWhenReenabled() {
        long ai = create(1, "agent", 5L);
        long manual = create(1, "manual", 5L);
        grant(sub(ai, 5));
        tx.execute(s -> plans.update(11, 5, plan(false, "https://other.test")));
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE retired=FALSE")).isEqualTo(2);
        tx.execute(s -> plans.update(11, 5, plan(true, "https://other.test")));
        assertThat(number("SELECT trigger_id FROM monitor_subscription WHERE retired=FALSE")).isEqualTo(manual);
        assertThat(number("SELECT trigger_id FROM monitor_subscription WHERE retired=TRUE")).isEqualTo(ai);
    }

    private void grant(long subscription) {
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                VALUES(?,1,11,'AI_SUBSCRIBE',?)
                """, subscription, store.json(Map.of("probeId", 1, "probeVersion", 0, "planId", 5, "metric", "status_code",
                "sessionId", "setup", "bindingRevision", 1, "endpoint", "https://example.test")));
    }

    private AiOpsModels.PlanInput plan(boolean enabled, String endpoint) {
        return new AiOpsModels.PlanInput("plan", "Investigate", null, List.of(), List.of(), enabled, false,
                List.of(), null, null, List.of(), List.of(endpoint), false);
    }

    private MonitorPlanImpact.Impact impact() {
        return tx.execute(s -> lifecycle.impact(5, OWNER).getData());
    }

    private void retire(MonitorPlanImpact.Impact preview, boolean rules, boolean probes) {
        tx.execute(s -> lifecycle.retire(5, new MonitorPlanController.Retirement(preview.token(), rules, probes), OWNER));
    }

    private long create(long probe, String key, Long... ids) {
        return tx.execute(s -> api.create(probe, input(key, null, 400, ids), OWNER).getData());
    }

    private Input input(String key, Long version, double threshold, Long... ids) {
        return new Input(key, 0, version, key, "status_code", "GTE", threshold, 2, null, 1, true, List.of(ids), List.of(), null);
    }

    private long sub(long trigger, long plan) {
        return number("SELECT id FROM monitor_subscription WHERE trigger_id=? AND plan_id=?", trigger, plan);
    }

    private long number(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
