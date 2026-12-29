package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.HostPermissionQueryService;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AiOpsRuleReconcilerTest {
    private static final long OWNER = 421;

    @Configuration
    @EnableTransactionManagement
    @Import({AiOpsStore.class, AiOpsTargets.class, AiOpsScopeChanges.class, AiOpsRuleReconciler.class,
            ClusterMembershipService.class, HostIdentityService.class, HostPermissionQueryService.class,
            LiteUserAccess.class, MonitorTriggerEngine.class})
    static class Config {
        @Bean DataSource data() { return new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""); }
        @Bean JdbcTemplate jdbc(DataSource data) { return new JdbcTemplate(data); }
        @Bean DataSourceTransactionManager manager(DataSource data) { return new DataSourceTransactionManager(data); }
        @Bean TransactionTemplate tx(DataSourceTransactionManager manager) { return new TransactionTemplate(manager); }
        @Bean ObjectMapper mapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @MockitoBean UserRepository users;
    @MockitoBean AgentRepository agents;
    @MockitoBean ClusterAgentRepository members;
    @MockitoBean HostAclService acl;
    @MockitoBean AiOpsNativeMonitors nativeMonitors;
    @MockitoBean MonitorProbeService monitors;
    @MockitoSpyBean HostPermissionQueryService permissions;
    @Autowired AiOpsStore store;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ApplicationEventPublisher events;
    @Autowired ClusterMembershipService clusters;
    @Autowired HostIdentityService identities;
    @Autowired AiOpsTargets targets;
    @Autowired AiOpsRuleReconciler reconciler;
    @Autowired MonitorTriggerEngine engine;
    private long probe;

    @BeforeEach
    void setup() {
        for (var table : List.of("monitor_delivery", "monitor_subscription_change", "monitor_subscription",
                "monitor_trigger_change", "monitor_trigger", "monitor_probe_run", "monitor_probe",
                "ai_ops_start", "ai_ops_incident", "ai_ops_signal_state", "ai_ops_network_probe",
                "ai_ops_collector_consent", "ai_ops_rule_instance", "ai_ops_rule", "ai_ops_plan",
                "cluster_agent", "cluster", "host_identity", "agent")) {
            jdbc.update("DELETE FROM " + table);
        }
        var user = new User();
        user.setId(OWNER);
        user.setStatus(1);
        when(users.findById(OWNER)).thenReturn(Optional.of(user));
        jdbc.update("DELETE FROM sys_user WHERE id=?", OWNER);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(?,'ops-owner','unused','USER',1)", OWNER);
        jdbc.update("INSERT INTO cluster(id,name) VALUES(11,'east'),(22,'west')");
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('worker','worker','192.0.2.1',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('worker',7,1)");
        probe = store.insert("""
                INSERT INTO monitor_probe(name,kind,target,target_agent_id,target_generation,consume_shell_version,
                    interval_seconds,timeout_seconds,created_by,result_contract_json)
                VALUES('Usage','SHELL','worker','worker',7,1,60,5,?,'{"metrics":[{"key":"value","unit":"%"}]}')
                """, OWNER);
    }

    private void liveWorker() {
        clusters.addAgents(11L, List.of("worker"));
        when(acl.isActiveGeneration(OWNER, "worker", 7)).thenAnswer(call ->
                identities.activeGeneration("worker").orElse(0) == 7);
        when(members.findByAgentId("worker")).thenAnswer(call -> jdbc.query(
                "SELECT cluster_id FROM cluster_agent WHERE agent_id='worker'", (rs, n) -> {
                    var member = new ClusterAgent();
                    member.setClusterId(rs.getLong(1));
                    member.setAgentId("worker");
                    return member;
                }));
    }

    private void rejoin() {
        clusters.removeAgent(11L, "worker");
        clusters.addAgents(11L, List.of("worker"));
    }

    @Test
    void dirtyWorkPrecedesTheBoundedSafetyPassAndHealthyPlansStayIdle() {
        long old = plan("agent", "worker");
        jdbc.update("UPDATE ai_ops_plan SET reconciled_at=TIMESTAMPADD(MINUTE,-10,CURRENT_TIMESTAMP(6))");
        var before = checked(old);
        for (int n = 0; n < 17; n++) plan("agent", "worker");
        reconciler.sweep();
        assertThat(dirty()).hasSize(1);
        assertThat(checked(old)).isEqualTo(before);
        reconciler.sweep();
        assertThat(dirty()).isEmpty();
        assertThat(checked(old)).isAfter(before);
        clearInvocations(permissions, nativeMonitors);
        reconciler.sweep();
        verifyNoInteractions(permissions, nativeMonitors);
    }

    @Test
    void membershipIdentityAndAccountChangesAreHintsOnlyAfterCommit() {
        long east = plan("cluster", "11");
        long west = plan("cluster", "22");
        long host = plan("agent", "worker");
        reconciler.sweep();
        tx.executeWithoutResult(status -> {
            clusters.addAgents(11L, List.of("worker"));
            status.setRollbackOnly();
        });
        assertThat(dirty()).isEmpty();
        clusters.addAgents(11L, List.of("worker"));
        assertThat(dirty()).containsExactly(east);
        reconciler.sweep();
        clusters.addAgents(11L, List.of("worker"));
        tx.executeWithoutResult(status -> identities.activate(identities.lock("worker")));
        assertThat(dirty()).isEmpty();
        tx.executeWithoutResult(status -> identities.rotate(identities.lock("worker")));
        assertThat(dirty()).containsExactly(east, host);
        reconciler.sweep();
        tx.executeWithoutResult(status -> events.publishEvent(new UserSessionsRevokedEvent(OWNER)));
        assertThat(dirty()).containsExactly(east, west, host);
    }

    @Test
    void aSecondDirtyMarkDuringReconciliationSurvivesTheSuccessWrite() {
        long plan = plan("agent", "worker");
        jdbc.update("UPDATE ai_ops_plan SET reconciliation_error='AI_OPS_RECONCILIATION_FAILED'");
        doAnswer(invocation -> {
            jdbc.update("UPDATE ai_ops_plan SET reconciled_at=NULL WHERE id=?", plan);
            return null;
        }).doNothing().when(nativeMonitors).reconcile(any());
        reconciler.sweep();
        assertThat(dirty()).containsExactly(plan);
        reconciler.sweep();
        assertThat(dirty()).isEmpty();
        assertThat(store.plan(plan, false).reconciliationError()).isNull();
        verify(nativeMonitors, times(2)).reconcile(any());
    }

    @Test
    void aPermissionFailureDoesNotRetireBindingsOrLoseTheRetry() {
        long plan = plan("cluster", "11");
        long trigger = trigger(plan);
        hit();
        doThrow(new BusinessException(503, "Host permissions unavailable")).doCallRealMethod()
                .when(permissions).queryClusters(eq(OWNER), anyList(), anyInt());
        reconciler.sweep();
        assertThat(store.plan(plan, false).reconciliationError()).isEqualTo("AI_OPS_RECONCILIATION_FAILED");
        assertThat(number("SELECT binding_revision FROM monitor_subscription")).isOne();
        assertThat(number("SELECT hit_count FROM monitor_trigger WHERE id=?", trigger)).isOne();
        reconciler.sweep();
        assertThat(store.plan(plan, false).reconciliationError()).isNull();
        assertThat(number("SELECT binding_revision FROM monitor_subscription")).isEqualTo(2);
        assertThat(number("SELECT hit_count FROM monitor_trigger WHERE id=?", trigger)).isZero();
        reconciler.reconcile(plan);
        assertThat(number("SELECT binding_revision FROM monitor_subscription")).isEqualTo(2);
        verifyNoInteractions(acl, members);
    }

    @Test
    void networkLinksUseTheBatchScopeAndRetireOnlyStaleLegacyIncidents() {
        long plan = plan("agent", "worker");
        for (long generation : List.of(7L, 8L)) {
            long network = store.insert("""
                    INSERT INTO monitor_probe(name,kind,target,interval_seconds,timeout_seconds,created_by)
                    VALUES('Site','HTTP','example.test',60,10,?)
                    """, OWNER);
            jdbc.update("""
                    INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked,agent_id,generation)
                    VALUES(?,?,1,TRUE,'worker',?)
                    """, plan, network, generation);
            jdbc.update("""
                    INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                        session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                    VALUES(?,?,0,1,?,'site','FIRING',?,'{}','{}','{}',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                    """, plan, network, OWNER, "test-" + generation);
        }
        reconciler.sweep();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_signal_state WHERE plan_id=?", plan)).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT session_id FROM ai_ops_incident WHERE status='FIRING'", String.class))
                .containsExactly("test-7");
        jdbc.update("UPDATE monitor_probe SET version=1 WHERE kind='HTTP'");
        reconciler.reconcile(plan);
        assertThat(number("SELECT COUNT(*) FROM ai_ops_incident WHERE status='RETIRED'")).isEqualTo(2);
        verifyNoInteractions(acl, members);
    }

    @Test
    void aSilentSharedBindingCannotInheritThePreDepartureHitEvenWhenBothEditsPrecedeTheSweep() {
        clusters.addAgents(11L, List.of("worker"));
        clusters.addAgents(22L, List.of("worker"));
        long east = plan("cluster", "11");
        long both = plan("cluster", "11", "22");
        long trigger = trigger(east, both);
        reconciler.sweep();
        hit();
        assertThat(number("SELECT COUNT(*) FROM monitor_delivery")).isZero();
        clusters.removeAgent(11L, "worker");
        clusters.addAgents(11L, List.of("worker"));
        reconciler.sweep();
        assertThat(number("SELECT binding_revision FROM monitor_subscription WHERE plan_id=?", east)).isEqualTo(2);
        assertThat(number("SELECT binding_revision FROM monitor_subscription WHERE plan_id=?", both)).isOne();
        assertThat(number("SELECT trigger_id FROM monitor_subscription WHERE plan_id=?", both)).isEqualTo(trigger);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe")).isOne();
        hit();
        assertThat(deliveries()).containsExactly(both);
        hit();
        assertThat(deliveries()).containsExactlyInAnyOrder(east, both);
        verifyNoInteractions(acl, members);
    }

    @Test
    void aReturningPlanKeepsTheWindowButNotTheUnclosedReadingOfASharedSource() {
        clusters.addAgents(11L, List.of("worker"));
        clusters.addAgents(22L, List.of("worker"));
        long east = plan("cluster", "11");
        long both = plan("cluster", "11", "22");
        long shared = trigger(east, both);
        jdbc.update("UPDATE monitor_trigger SET window_seconds=120 WHERE id=?", shared);
        reconciler.sweep();
        scheduledSlot(0, true);
        rejoin();
        reconciler.sweep();
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE window_seconds=120")).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE window_state_json IS NOT NULL")).isOne();
        scheduledSlot(60, false);
        scheduledSlot(120, true);
        assertThat(deliveries()).isEmpty();
        scheduledSlot(180, true);
        assertThat(deliveries()).containsExactly(both);
        scheduledSlot(240, true);
        assertThat(deliveries()).containsExactly(both);
        scheduledSlot(300, true);
        assertThat(deliveries()).containsExactlyInAnyOrder(east, both);
    }

    private void scheduledSlot(int seconds, boolean valid) {
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,finished_at,result_json,run_intent,
                    scheduled_for,reading_valid,evaluation_state,evaluate_after)
                VALUES(?,0,?,CURRENT_TIMESTAMP(6),?,'SCHEDULED',?,?,'PENDING',CURRENT_TIMESTAMP(6))
                """, probe, valid ? "HEALTHY" : "UNKNOWN",
                valid ? "{\"value\":{\"key\":\"value\",\"unit\":\"%\",\"value\":90}}" : null,
                LocalDateTime.of(2026, 1, 1, 0, 0).plusSeconds(seconds), valid);
        engine.evaluate(probe);
    }

    @Test
    void aReturningBindingAlsoDiscardsSamplesTakenWhileAbsentAndFencesPendingEdges() {
        clusters.addAgents(11L, List.of("worker"));
        long plan = plan("cluster", "11");
        trigger(plan);
        hit();
        hit();
        assertThat(deliveries()).containsExactly(plan);
        clusters.removeAgent(11L, "worker");
        reconciler.sweep();
        assertThat(deliveries()).isEmpty();
        hit();
        clusters.addAgents(11L, List.of("worker"));
        reconciler.sweep();
        assertThat(number("SELECT binding_revision FROM monitor_subscription")).isEqualTo(3);
        hit();
        assertThat(deliveries()).isEmpty();
        hit();
        assertThat(deliveries()).containsExactly(plan);
    }

    @Test
    void deliveryAndPendingInvestigationRequireTheOriginalCoverageBeforeTheSweep() {
        liveWorker();
        clusters.addAgents(22L, List.of("worker"));
        long east = plan("cluster", "11");
        long both = plan("cluster", "11", "22");
        trigger(east, both);
        reconciler.sweep();
        var delivery = new MonitorTriggerDelivery(store, targets, tx, null, null);
        var context = new AiOpsIncidentContext(store, targets);
        hit();
        hit();
        rejoin();
        // An unrelated audit entry after return must not renew the original binding.
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                SELECT id,version,?,'WAKE_RESUME','{}' FROM monitor_subscription WHERE plan_id=?
                """, OWNER, east);
        delivery.sweep();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_incident WHERE plan_id=?", east)).isZero();
        var old = firing(both);
        var plan = store.plan(both, false);
        assertThat(context.canStart(plan, old)).isTrue();
        assertThat(store.start(old.sessionId()).orElseThrow().status()).isEqualTo("PENDING");

        clusters.removeAgent(22L, "worker");
        rejoin();
        assertThat(targets.current(plan.definition(), OWNER, "worker", 7L)).isTrue();
        assertThat(context.canStart(plan, old)).isFalse();
        assertThat(context.current(plan, old, true)).isFalse();
        reconciler.sweep();
        assertThat(store.start(old.sessionId()).orElseThrow().status()).isEqualTo("CANCELLED");
        hit();
        hit();
        delivery.sweep();
        var fresh = firing(both);
        assertThat(fresh.id()).isNotEqualTo(old.id());
        assertThat(context.canStart(plan, fresh)).isTrue();
        assertThat(context.canStart(store.plan(east, false), firing(east))).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void membershipLostAfterAdmissionRejectsTheActualChatBindBeforeReconciliation() {
        liveWorker();
        long plan = plan("cluster", "11");
        trigger(plan);
        hit();
        hit();
        new MonitorTriggerDelivery(store, targets, tx, null, null).sweep();
        var incident = firing(plan);
        var chat = mock(AiChatService.class);
        ObjectProvider<AiChatService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(chat);
        var worker = new AiOpsSessionWorker(store, targets, new AiOpsIncidentContext(store, targets),
                mock(AiOpsChatSessions.class), new ChatRunRepository(jdbc), mock(ChatModelFactory.class), provider, tx);
        doAnswer(call -> {
            rejoin();
            BiConsumer<String, String> bind = call.getArgument(3);
            bind.accept("stale-run", incident.sessionId());
            return null;
        }).when(chat).startOperationsRun(any(), eq(OWNER), eq("ai-ops"), any());
        worker.sweep();
        verify(chat).startOperationsRun(any(), eq(OWNER), eq("ai-ops"), any());
        var start = store.start(incident.sessionId()).orElseThrow();
        assertThat(start.runId()).isNull();
        assertThat(start.status()).isEqualTo("FAILED");
    }

    @Test
    void aHeartbeatReceivedWhileAbsentCannotSeedTheReturningDestinationsStreak() {
        clusters.addAgents(11L, List.of("worker"));
        clusters.addAgents(22L, List.of("worker"));
        long east = plan("cluster", "11");
        long both = plan("cluster", "11", "22");
        long shared = trigger(east, both);
        jdbc.update("""
                UPDATE monitor_probe SET kind='HEARTBEAT',consume_shell_version=NULL,
                    config_json='{"aggregation":"HOST"}',result_contract_json='{"metrics":[{"key":"cpu_percent","unit":"%"}]}'
                WHERE id=?
                """, probe);
        jdbc.update("UPDATE monitor_trigger SET metric='cpu_percent'");
        jdbc.update("UPDATE monitor_subscription SET authorized_metric='cpu_percent'");
        reconciler.sweep();
        clusters.removeAgent(11L, "worker");
        var absent = now();
        clusters.addAgents(11L, List.of("worker"));
        reconciler.sweep();
        assertThat(number("""
                SELECT COUNT(*) FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                WHERE s.plan_id=? AND s.measure_after>? AND t.measure_after>? AND t.id<>?
                """, east, absent, absent, shared)).isOne();
        assertThat(number("""
                SELECT COUNT(*) FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                WHERE s.plan_id=? AND s.measure_after IS NULL AND t.measure_after IS NULL AND t.id=?
                """, both, shared)).isOne();
        heartbeat("absent", absent);
        heartbeat("first", now());
        assertThat(deliveries()).containsExactly(both);
        heartbeat("second", now());
        assertThat(deliveries()).containsExactlyInAnyOrder(east, both);
    }

    private void heartbeat(String id, LocalDateTime sampled) {
        var result = Map.of("cpu_percent", Map.of("key", "cpu_percent", "value", 90, "unit", "%"),
                "_sample", Map.of("agentId", "worker", "generation", 7, "sampleId", id, "value", 90,
                        "sampledAt", sampled.toString(), "receivedAt", sampled.toString()));
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,finished_at,result_json,run_intent,
                    reading_valid,evaluation_state,evaluate_after)
                VALUES(?,0,'HEALTHY',CURRENT_TIMESTAMP(6),?,'PASSIVE',TRUE,'PENDING',CURRENT_TIMESTAMP(6))
                """, probe, store.json(result));
        engine.evaluate(probe);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe_run WHERE evaluation_state<>'DONE'")).isZero();
    }

    @Test
    void aHostBoundNetworkEpisodeCannotRecoverOrRestartAcrossAnUnobservedDeparture() {
        liveWorker();
        long id = plan("cluster", "11");
        var plan = store.plan(id, false);
        long network = store.insert("""
                INSERT INTO monitor_probe(name,kind,target,interval_seconds,timeout_seconds,created_by)
                VALUES('Site','HTTP','example.test',60,10,?)
                """, OWNER);
        jdbc.update("""
                INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked,agent_id,generation)
                VALUES(?,?,1,TRUE,'worker',7)
                """, id, network);
        reconciler.sweep();
        var context = new AiOpsIncidentContext(store, targets);
        var incidents = new AiOpsIncidents(store, targets, context, new AiOpsFaultGroups(store));
        networkSample(incidents, network, 1, 503);
        var old = firing(id);
        assertThat(context.canStart(plan, old)).isTrue();
        var binding = new AiOpsRepairScope.Binding(OWNER, old.sessionId(), id, old.id(), "worker", 7);
        OpsChatAdmission.bind(jdbc, old.sessionId(), "bound");
        tx.executeWithoutResult(s -> assertThat(context.resolveRepairScopeAtSend(binding)).isPresent());
        jdbc.update("""
                INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,archived,created_at)
                VALUES('episode-host','HOST','worker',7,'fixture','resource-host',FALSE,CURRENT_TIMESTAMP)
                """);
        var proof = new ResourceScope("episode-host", ResourceType.HOST, "worker", 7, OWNER, null,
                List.of(new ResourceScope.HostTarget("worker", 7)));
        var frozen = new DispatchProvenance(3, DispatchProvenance.Mode.HOST_SELECTION, OWNER,
                DispatchSource.chatSession(old.sessionId(), null), old.sessionId(), null, null, null, null,
                0, 0, null, List.of(proof), new DispatchProvenance.Incident(id, plan.version(), old.id(), "bound"));
        tx.executeWithoutResult(s -> {
            assertThat(context.permitsTaskSend(frozen, "worker", 7)).isTrue();
            assertThat(context.permitsTaskSend(frozen, "worker", 8)).isFalse();
            assertThat(context.permitsTaskSend(frozen, "other", 7)).isFalse();
        });
        rejoin();
        assertThat(context.canStart(plan, old)).isFalse();
        assertThat(context.resolveRepairScope(binding, true)).isEmpty();
        tx.executeWithoutResult(s -> assertThat(context.resolveRepairScopeAtSend(binding)).isEmpty());
        tx.executeWithoutResult(s -> assertThat(context.permitsTaskSend(frozen, "worker", 7)).isFalse());
        networkSample(incidents, network, 2, 200);
        assertThat(firing(id).id()).isEqualTo(old.id());
        assertThat(number("SELECT last_run_id FROM ai_ops_signal_state WHERE probe_id=?", network)).isOne();
        reconciler.sweep();
        assertThat(store.incident(old.id()).orElseThrow().status()).isEqualTo("RETIRED");
        networkSample(incidents, network, 3, 503);
        var fresh = firing(id);
        assertThat(fresh.previousSessionId()).isNull();
        assertThat(context.canStart(plan, fresh)).isTrue();
        assertThat(context.canStart(plan, old)).isFalse();
    }

    private void networkSample(AiOpsIncidents incidents, long network, long run, double value) {
        tx.executeWithoutResult(status -> incidents.observe(new MonitorObservation(network, 0, run, "HTTP",
                "example.test", null, null, now(), null,
                Map.of("status_code", new Metric("status_code", value, "code")))));
    }

    private LocalDateTime now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", LocalDateTime.class);
    }

    private AiOpsStore.IncidentRow firing(long plan) {
        long id = number("SELECT id FROM ai_ops_incident WHERE plan_id=? AND status='FIRING'", plan);
        return store.incident(id).orElseThrow();
    }

    @Test
    void aManagedCollectorDoesNotReuseAnOldProbeGrantAfterMembershipAba() {
        liveWorker();
        clusters.addAgents(22L, List.of("worker"));
        long plan = plan("cluster", "11", "22");
        var input = new AiOpsModels.RuleInput("root", "DISK_ROOT_PERCENT", "GT", 80.0, 60, 10, true, "test", null);
        long rule = managed(plan, input);
        var access = new AiOpsManagedProbeAccess(store, targets);
        reconciler.sweep();
        verifyNoInteractions(monitors);
        rejoin();
        assertThat(access.permits(probe, 0, OWNER, "worker", 7)).isTrue();
        assertThat(canSend(access, probe)).isTrue();
        clusters.removeAgent(22L, "worker");
        rejoin();
        assertThat(access.permits(probe, 0, OWNER, "worker", 7)).isFalse();
        assertThat(canSend(access, probe)).isFalse();
        reconciler.sweep();
        verify(monitors).retireManaged(probe);
        long replacement = store.instances(rule).get(0).probeId();
        assertThat(replacement).isNotEqualTo(probe);
        assertThat(access.permits(replacement, 0, OWNER, "worker", 7)).isTrue();
        assertThat(canSend(access, replacement)).isTrue();
        assertThat(canSend(access, probe)).isFalse();
        jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id='worker'");
        assertThat(canSend(access, replacement)).isFalse();
    }

    private boolean canSend(AiOpsManagedProbeAccess access, long id) {
        return Boolean.TRUE.equals(tx.execute(status -> access.permitsAtSend(id, 0, OWNER, "worker", 7)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ownerConsentCannotBeConfirmedReusedOrRequestedForAStaleCollector() {
        liveWorker();
        var plan = store.plan(plan("cluster", "11"), false);
        var input = new AiOpsModels.RuleInput("Idle", "CUSTOM_SHELL", "GT", 80.0, 60, 10, false,
                null, null, null, "awk '{print $2}' /proc/uptime", "s");
        var rule = store.rule(plan.id(), managed(plan.id(), input));
        var risks = mock(CommandRiskEngine.class);
        var signatures = mock(DispatchConfirmationHmac.class);
        var confirmations = mock(DispatchConfirmationRepository.class);
        var service = mock(DispatchConfirmationService.class);
        ObjectProvider<DispatchConfirmationService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(service);
        var approvals = new AiOpsCollectorApprovals(store, targets, risks, signatures, confirmations, provider, null);
        String script = AiOpsCollectors.script(input);
        when(risks.assessScript(script)).thenReturn(RiskAssessment.of(RiskLevel.MEDIUM, List.of()));
        var task = new Task();
        task.setId("collector-review");
        when(service.submitCollector(any(), eq(OWNER), isNull(), any())).thenReturn(task);
        tx.executeWithoutResult(s -> approvals.request(plan, rule, OWNER, null));
        var consent = approvals.consent(rule.id());
        var approval = new DispatchConfirmation();
        approval.setPendingTaskId(task.getId());
        approval.setSource(AiOpsCollectorApprovals.SOURCE);
        approval.setScriptType("shell");
        approval.setStatus("pending");
        approval.setSubmittedBy(OWNER);
        approval.setTimeoutSeconds(10);
        approval.setRiskLevel("MEDIUM");
        approval.setFinalScript(script);
        var scope = new AiOpsCollectorApprovals.Scope(plan.id(), plan.version(), rule.id(), consent.fingerprint(), consent.probes());
        approval.setTargetsJson(store.json(scope));
        when(signatures.valid(approval)).thenReturn(true);
        when(confirmations.findByPendingTaskId(task.getId())).thenReturn(Optional.of(approval));
        tx.executeWithoutResult(s -> assertThat(approvals.confirm(approval, OWNER)).isEqualTo(rule.id()));
        approval.setDecidedAt(now());
        approval.setDecidedBy(OWNER);
        approval.setApprovedCollectorRuleId(rule.id());
        approval.setStatus("approved");
        var collector = new MonitorProbe();
        collector.setId(probe);
        collector.setCreatedBy(OWNER);
        collector.setTargetAgentId("worker");
        collector.setTargetGeneration(7L);
        collector.setScriptContent(script);
        collector.setIntervalSeconds(input.intervalSeconds());
        collector.setTimeoutSeconds(input.timeoutSeconds());
        assertThat(approvals.permits(collector, RiskLevel.MEDIUM)).isTrue();
        assertThat(approvals.needsApprovalBeforeTrial(plan, rule)).isFalse();
        approval.setTargetsJson(store.json(scope.targets()));
        assertThat(approvals.permits(collector, RiskLevel.MEDIUM)).isFalse();
        assertThat(approvals.needsApprovalBeforeTrial(plan, rule)).isTrue();
        approval.setTargetsJson(store.json(scope));
        var enabled = new AiOpsModels.RuleInput(input.name(), input.collector(), input.comparator(),
                input.threshold(), input.intervalSeconds(), input.timeoutSeconds(), true, null, null, null,
                input.scriptContent(), input.metricUnit());
        jdbc.update("UPDATE ai_ops_rule SET enabled=TRUE,definition_json=? WHERE id=?", store.json(enabled), rule.id());
        jdbc.update("UPDATE ai_ops_rule_instance SET status='ACTIVE' WHERE rule_id=?", rule.id());
        jdbc.update("UPDATE monitor_probe SET enabled=TRUE,script_content=? WHERE id=?", script, probe);
        doAnswer(call -> jdbc.update("UPDATE monitor_probe SET enabled=FALSE,version=version+1 WHERE id=?", probe))
                .when(monitors).suspendManaged(probe);
        when(monitors.updateManaged(eq(probe), any())).thenAnswer(call -> {
            MonitorProbeService.ProbeInput config = call.getArgument(1);
            jdbc.update("UPDATE monitor_probe SET enabled=?,version=version+1 WHERE id=?", config.enabled(), probe);
            return collector;
        });
        var access = new AiOpsManagedProbeAccess(store, targets);
        switchPlan(plan, false);
        assertThat(access.permits(probe, 1, OWNER, "worker", 7)).isFalse();
        assertThat(approvals.permits(collector, RiskLevel.MEDIUM)).isFalse();
        switchPlan(plan, true);
        var resumed = store.plan(plan.id(), false);
        var current = store.rule(plan.id(), rule.id());
        assertThat(access.permits(probe, 0, OWNER, "worker", 7)).isFalse();
        assertThat(access.permits(probe, 2, OWNER, "worker", 7)).isTrue();
        assertThat(approvals.permits(collector, RiskLevel.MEDIUM)).isTrue();
        assertThat(approvals.permits(collector, RiskLevel.HIGH)).isFalse();
        var activity = AiOpsRuleActivity.evaluate(approvals, resumed, current, Map.of("worker", 7L),
                store.ruleInstanceStates(resumed, rule.id()), now(), null);
        assertThat(activity.authorization().status()).isEqualTo("approved");
        assertThat(activity.current()).singleElement().matches(activity::active);
        verify(monitors, never()).retireManaged(probe);
        rejoin();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> approvals.confirm(approval, OWNER)))
                .hasMessage("AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED");
        assertThat(approvals.permits(collector, RiskLevel.MEDIUM)).isFalse();
        assertThat(approvals.needsApprovalBeforeTrial(plan, rule)).isTrue();
        assertThat(approvals.currentAuthorization(plan, rule, script, consent.probes(), true, now()).permitsTrial()).isFalse();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> approvals.request(plan, rule, OWNER, null)))
                .hasMessage("AI_OPS_COLLECTOR_NO_TARGETS");
        verify(service).submitCollector(any(), eq(OWNER), isNull(), eq(scope));
        reconciler.sweep();
        assertThat(approvals.needsApprovalBeforeTrial(plan, rule)).isTrue();
        assertThat(approvals.grants(plan, rule)).singleElement().satisfies(grant -> {
            assertThat(grant.probeId()).isNotEqualTo(probe);
            assertThat(grant.generation()).isEqualTo(7);
        });
    }

    private void switchPlan(AiOpsStore.PlanRow plan, boolean enabled) {
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE ai_ops_plan SET enabled=?,definition_json=?,version=version+1 WHERE id=?",
                    enabled, store.json(plan.definition().withEnabled(enabled)), plan.id());
            reconciler.reconcile(plan.id());
        });
    }

    private long managed(long plan, AiOpsModels.RuleInput input) {
        long rule = store.insert("""
                INSERT INTO ai_ops_rule(plan_id,version,probe_revision,definition_json,enabled) VALUES(?,1,1,?,?)
                """, plan, store.json(input), input.enabled());
        jdbc.update("UPDATE monitor_probe SET managed=TRUE,enabled=?,created_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                input.enabled(), probe);
        jdbc.update("""
                INSERT INTO ai_ops_rule_instance(rule_id,plan_id,agent_id,generation,probe_id,rule_version,status)
                VALUES(?,?,'worker',7,?,1,?)
                """, rule, plan, probe, input.enabled() ? "ACTIVE" : "PAUSED");
        when(monitors.createManaged(eq(OWNER), any())).thenAnswer(call -> {
            var replacement = new MonitorProbe();
            replacement.setId(store.insert("""
                    INSERT INTO monitor_probe(name,kind,target,target_agent_id,target_generation,managed,enabled,
                        interval_seconds,timeout_seconds,created_by) VALUES('New','SHELL','worker','worker',7,TRUE,?,60,5,?)
                    """, input.enabled(), OWNER));
            replacement.setTargetGeneration(7L);
            return replacement;
        });
        return rule;
    }

    private long plan(String type, String... ids) {
        var input = new AiOpsModels.PlanInput("Plan", "Check", type, List.of(ids), List.of(), true, false,
                List.of(), null, null, List.of());
        return store.insert("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled) VALUES(?,1,'Plan',?,TRUE)
                """, OWNER, store.json(input));
    }

    private long trigger(long... plans) {
        long trigger = store.insert("""
                INSERT INTO monitor_trigger(probe_id,probe_version,owner_id,name,metric,unit,comparator,threshold,consecutive)
                VALUES(?,0,?,'High','value','%','GT',80,2)
                """, probe, OWNER);
        for (long plan : plans) {
            jdbc.update("""
                    INSERT INTO monitor_subscription(trigger_id,destination,authorized_metric,plan_id,agent_id,generation)
                    VALUES(?,?,'value',?,'worker',7)
                    """, trigger, "PLAN:" + plan, plan);
        }
        return trigger;
    }

    private void hit() {
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,finished_at,result_json,
                    reading_valid,evaluation_state,evaluate_after)
                VALUES(?,0,'HEALTHY',CURRENT_TIMESTAMP(6),'{"value":{"key":"value","unit":"%","value":90}}',
                    TRUE,'PENDING',CURRENT_TIMESTAMP(6))
                """, probe);
        engine.evaluate(probe);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe_run WHERE evaluation_state<>'DONE'")).isZero();
    }

    private List<Long> deliveries() {
        return jdbc.queryForList("""
                SELECT s.plan_id FROM monitor_delivery d JOIN monitor_subscription s ON s.id=d.subscription_id
                WHERE d.status='PENDING' AND d.edge='FIRING' ORDER BY s.plan_id
                """, Long.class);
    }

    private List<Long> dirty() {
        return jdbc.queryForList("SELECT id FROM ai_ops_plan WHERE reconciled_at IS NULL ORDER BY id", Long.class);
    }

    private LocalDateTime checked(long id) {
        return jdbc.queryForObject("SELECT reconciled_at FROM ai_ops_plan WHERE id=?", LocalDateTime.class, id);
    }

    private long number(String sql, Object... params) {
        return jdbc.queryForObject(sql, Long.class, params);
    }
}
