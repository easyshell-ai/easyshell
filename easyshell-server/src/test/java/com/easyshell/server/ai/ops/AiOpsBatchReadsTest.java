package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.monitor.service.MonitorProbeEvidenceVerifier;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AiOpsBatchReadsTest {
    private final AtomicInteger queries = new AtomicInteger();
    private JdbcTemplate jdbc;
    private AiOpsStore store;
    private AiOpsIncidents incidents;

    @BeforeEach
    void setup() {
        // Direct service calls without a transaction: one connection checkout per JDBC statement.
        jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "") {
            @Override
            public Connection getConnection() throws SQLException {
                queries.incrementAndGet();
                return super.getConnection();
            }
        });
        store = new AiOpsStore(jdbc, new ObjectMapper().findAndRegisterModules());
        incidents = new AiOpsIncidents(store, null, null, new AiOpsFaultGroups(store));
    }

    @Test
    void incidentBudgetIsIndependentOfPageSizeAndAttemptsStayOnTheOriginalTurn() {
        jdbc.batchUpdate("""
                INSERT INTO ai_ops_incident(id,plan_id,rule_id,probe_id,probe_version,binding_version,actor_id,target,
                    status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(?,19,1,1,1,1,?,'host',?,?,'{}','{}','{}',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, IntStream.rangeClosed(1, 501).mapToObj(id -> new Object[] {
                id, id == 501 ? 42 : 41, id == 499 ? "RECOVERED" : "FIRING", "session-" + id}).toList());
        jdbc.update("""
                INSERT INTO ai_ops_start(incident_id,session_id,plan_id,plan_version,actor_id,status)
                SELECT id,session_id,plan_id,1,actor_id,'PENDING' FROM ai_ops_incident WHERE id<>499
                """);
        jdbc.update("UPDATE ai_ops_start SET run_id='first',status='COMPLETED' WHERE incident_id=500");
        jdbc.update("UPDATE ai_ops_start SET run_id='legacy' WHERE incident_id=497");
        jdbc.update("UPDATE ai_ops_start SET actor_id=42 WHERE incident_id=496");
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES
                ('original','session-500',41,'COMPLETED'),('next','session-500',41,'RUNNING')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status) VALUES
                ('first','original','session-500',1,'SUSPENDED'),('resumed','original','session-500',2,'COMPLETED'),
                ('foreign','original','session-501',3,'RUNNING'),('later','next','session-500',1,'COMPLETED'),
                ('later-resume','next','session-500',4,'RUNNING')
                """);
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,version)
                VALUES(2,'current','HTTP','https://example.org',60,10,41,1),
                      (3,'stale','HTTP','https://example.org',60,10,41,2)
                """);
        for (int id : List.of(500, 498)) {
            jdbc.batchUpdate("""
                    INSERT INTO ai_ops_fault_signal(incident_id,rule_id,probe_id,probe_version,binding_version,latest_json)
                    VALUES(?,?,?,1,1,?)
                    """, IntStream.rangeClosed(1, 11).mapToObj(rule -> new Object[] {
                    id, rule, rule, "{\"runId\":" + id + "}"}).toList());
        }
        jdbc.update("""
                UPDATE ai_ops_fault_signal SET recovered_at=CURRENT_TIMESTAMP(6),recovery_json='{"runId":9}'
                WHERE rule_id IN (4,5,6,7)
                """);

        for (int size : List.of(1, 12, 100)) {
            queries.set(0);
            var page = incidents.page(41L, 19L, null, null, null, 1, size);
            assertThat(queries.get()).isEqualTo(4);
            assertThat(page.counts()).containsExactlyInAnyOrderEntriesOf(Map.of("FIRING", 499L, "RECOVERED", 1L));
            assertThat(page.items()).hasSize(size);
            assertThat(page.items().get(0).start()).isEqualTo(new Start("session-500", "resumed", "COMPLETED", null));
        }
        queries.set(0);
        var all = incidents.list(41L, 19L, null, null, 600);
        assertThat(queries.get()).isEqualTo(3);
        assertThat(all).hasSize(500);
        assertThat(all.get(1).start()).isNull();
        assertThat(all.get(2).start()).isEqualTo(new Start("session-498", null, "PENDING", null));
        assertThat(all.get(3).start().runId()).isEqualTo("legacy");
        assertThat(all.get(4).start()).isNull();
        for (var row : List.of(all.get(0), all.get(2))) {
            assertThat(row.relatedEvidence()).extracting(RelatedEvidence::ruleId, RelatedEvidence::status)
                    .containsExactly(tuple(2L, "FIRING"), tuple(3L, "UNVERIFIED"), tuple(8L, "UNVERIFIED"),
                            tuple(9L, "UNVERIFIED"), tuple(10L, "UNVERIFIED"), tuple(11L, "UNVERIFIED"),
                            tuple(4L, "RECOVERED"), tuple(5L, "RECOVERED"));
            assertThat(row.relatedEvidence()).allMatch(signal -> signal.latest().runId() == row.id());
            assertThat(row.relatedEvidence().get(7).recovery().runId()).isEqualTo(9);
        }
        assertThat(incidents.page(41L, 19L, null, null, "FIRING", 2, 2).items())
                .extracting(Incident::id).containsExactly(497L, 496L);
        jdbc.update("UPDATE ai_chat_turn SET user_id=42 WHERE id='original'");
        assertThat(incidents.page(41L, 19L, null, null, null, 1, 1).items().get(0).start().runId())
                .isEqualTo("first");
        jdbc.update("UPDATE ai_ops_incident SET rule_id=NULL");
        queries.set(0);
        assertThat(incidents.list(41L, 19L, null, null, 500)).allMatch(i -> i.relatedEvidence().isEmpty());
        assertThat(queries.get()).isEqualTo(2);
        assertThat(incidents.list(43L, 19L, null, null, 500)).isEmpty();
    }

    @Test
    void historyIsCappedPerRuleBeforeFilteringOutOtherHosts() {
        jdbc.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(19,41,1,'ops','{}',TRUE)");
        var local = store.json(rule("local"));
        var remote = store.json(rule("remote"));
        for (int id : List.of(1, 2, 3, 4)) {
            jdbc.update("""
                    INSERT INTO ai_ops_rule(id,plan_id,version,probe_revision,definition_json,enabled,locked,deleted)
                    VALUES(?,19,102,1,?,FALSE,?,?)
                    """, id, id == 4 ? remote : local, id == 1, id == 3);
            jdbc.batchUpdate("""
                    INSERT INTO ai_ops_rule_change(rule_id,version,action,actor_id,definition_json)
                    VALUES(?,?,'UPDATE',41,?)
                    """, IntStream.rangeClosed(1, 102).mapToObj(v -> new Object[] {
                    id, v, id == 1 && v == 101 ? remote : local}).toList());
        }
        var sessions = mock(AiOpsSessionAccess.class);
        var tools = new AiToolContext(41L, null, "ops_config_test", new AiToolContext.Global());
        when(sessions.require(tools, false)).thenReturn(new AiOpsSessionAccess.Scope(store.plan(19, false), null,
                tools.executionMode(), true, Map.of("local", 1L), List.of(), null));
        var plans = new AiOpsPlans(store, null, null, null, null, null, null);
        var rules = new AiOpsRules(store, plans, null, null, sessions, null, null, null);
        queries.set(0);
        var owner = rules.list(19, null);
        assertThat(queries.get()).isEqualTo(4);
        assertThat(owner).extracting(Rule::id).containsExactly(1L, 2L, 3L, 4L);
        assertThat(owner.get(0).locked()).isTrue();
        assertThat(owner.get(2).deleted()).isTrue();
        assertThat(owner).allSatisfy(r -> {
            assertThat(r.changes()).hasSize(100);
            assertThat(r.changes().get(0).version()).isEqualTo(102);
            assertThat(r.changes().get(99).version()).isEqualTo(3);
        });
        var bounded = rules.list(19, tools);
        assertThat(bounded).extracting(Rule::id).containsExactly(1L, 2L);
        assertThat(bounded.get(0).changes()).hasSize(99).extracting(Change::version).doesNotContain(101L, 2L, 1L);
        assertThat(bounded.get(1).changes()).isEqualTo(owner.get(1).changes());
    }

    private RuleInput rule(String host) {
        return new RuleInput("usage", "DISK_ROOT_PERCENT", "GT", 90., 60, 10, false, "test", host);
    }

    @Test
    void mixedCollectorListsBatchDecisionsAndRecheckConsentSignaturesAndContinuousMembership() {
        var definition = new PlanInput("watch", "uptime", "cluster", List.of("8", "9"), List.of(),
                true, false, List.of(), null, null, null);
        jdbc.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(19,41,1,'ops',?,TRUE)",
                store.json(definition));
        jdbc.update("""
                INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES
                    (8,'local','2026-01-01'),(9,'local','2026-01-01'),(9,'remote','2026-01-01')
                """);
        jdbc.update("INSERT INTO ai_ops_rule(id,plan_id,version,probe_revision,definition_json,enabled) VALUES(1,19,1,1,?,FALSE)",
                store.json(rule("local")));
        var targets = mock(AiOpsTargets.class);
        when(targets.generations(definition, 41)).thenReturn(Map.of("local", 7L, "remote", 7L));
        var sessions = mock(AiOpsSessionAccess.class);
        var tools = new AiToolContext(41L, null, "ops_config_test", new AiToolContext.Global());
        when(sessions.require(tools, false)).thenReturn(new AiOpsSessionAccess.Scope(store.plan(19, false), null,
                tools.executionMode(), true, Map.of("local", 7L), List.of(), null));
        var signatures = new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
        var decisions = new HashMap<String, DispatchConfirmation>();
        var confirmations = mock(DispatchConfirmationRepository.class);
        when(confirmations.findByPendingTaskIdIn(anyCollection())).thenAnswer(call -> {
            Collection<String> ids = call.getArgument(0);
            return decisions.values().stream().filter(d -> ids.contains(d.getPendingTaskId())).toList();
        });
        when(confirmations.findByPendingTaskId("task-5")).thenAnswer(call -> Optional.of(decisions.get("task-5")));
        var settings = mock(AgenticConfigService.class);
        var approvals = new AiOpsCollectorApprovals(store, targets, new CommandRiskEngine(settings), signatures,
                confirmations, null, null);
        var plans = new AiOpsPlans(store, targets, null, null, null, null, null);
        var rules = new AiOpsRules(store, plans, targets, null, sessions, null, approvals, null);
        for (int count : List.of(1, 19)) {
            while (decisions.size() < count) {
                var decision = approvedCollector(decisions.size() + 2, signatures);
                decisions.put(decision.getPendingTaskId(), decision);
            }
            queries.set(0);
            clearInvocations(confirmations, settings);
            var listed = rules.list(19, null);
            assertThat(queries.get()).isEqualTo(6);
            verify(confirmations).findByPendingTaskIdIn(anyCollection());
            verifyNoMoreInteractions(confirmations);
            verify(settings).getStringSet("ai.risk.banned-commands", Set.of());
            assertThat(listed).hasSize(count + 1);
            assertThat(listed.get(0).collector()).isEqualTo("DISK_ROOT_PERCENT");
            assertThat(listed.subList(1, listed.size())).allSatisfy(row -> {
                assertThat(row.approvalStatus()).isEqualTo("approved");
                assertThat(row.activeInstanceCount()).isEqualTo(2);
            });
        }

        approvals.clear(2);
        decisions.get("task-3").setIntentHmac("invalid");
        decisions.get("task-4").setStatus("rejected");
        var revoked = rules.list(19, null);
        assertThat(revoked.subList(1, 4)).extracting(Rule::activeInstanceCount).containsOnly(0L);
        assertThat(revoked.get(1).collectorTrial().status()).isEqualTo(CollectorTrialStatus.UNKNOWN);
        assertThat(revoked.get(2).collectorTrial().status()).isEqualTo(CollectorTrialStatus.SCOPE_CHANGED);
        assertThat(revoked.get(3).approvalStatus()).isEqualTo("rejected");
        assertThat(revoked.get(4).activeInstanceCount()).isEqualTo(2);

        // One uninterrupted membership still covers local; remote has no surviving path.
        jdbc.update("UPDATE cluster_agent SET created_at='2026-01-03' WHERE cluster_id=9");
        var partial = rules.list(19, null).get(4);
        assertThat(partial.approvalStatus()).isNull();
        assertThat(partial.collectorTrial().status()).isEqualTo(CollectorTrialStatus.SCOPE_CHANGED);
        assertThat(partial.activeInstanceCount()).isOne();
        assertThat(rules.detail(19, 5, null)).isEqualTo(partial);
        verify(confirmations).findByPendingTaskId("task-5");
        var restricted = rules.list(19, tools).get(4);
        assertThat(restricted.instances()).extracting(Instance::agentId).containsExactly("local");
        assertThat(restricted.activeInstanceCount()).isOne();
        assertThat(restricted.collectorTrial()).isEqualTo(partial.collectorTrial());
        jdbc.update("DELETE FROM cluster_agent WHERE cluster_id=8");
        assertThat(rules.list(19, tools).get(4).activeInstanceCount()).isZero();
    }

    private DispatchConfirmation approvedCollector(int id, DispatchConfirmationHmac signatures) {
        var script = "awk '{print $2 + " + id + "}' /proc/uptime";
        var input = new RuleInput("idle", "CUSTOM_SHELL", "GT", 80., 60, 10, true, null, null, null, script, "s");
        var frozen = new RuleInput("idle", "CUSTOM_SHELL", "GT", 80., 60, 10, false, null, null, null, script, "s");
        jdbc.update("INSERT INTO ai_ops_rule(id,plan_id,version,probe_revision,definition_json,enabled) VALUES(?,19,1,1,?,TRUE)",
                id, store.json(input));
        var probes = List.of(new AiOpsCollectorApprovals.ProbeGrant(2L * id, "local", 7),
                new AiOpsCollectorApprovals.ProbeGrant(2L * id + 1, "remote", 7));
        for (var probe : probes) {
            jdbc.update("""
                    INSERT INTO monitor_probe(id,name,kind,target,target_agent_id,target_generation,managed,enabled,
                        interval_seconds,timeout_seconds,created_by,created_at,script_content)
                    VALUES(?,'idle','SHELL',?,?,7,TRUE,TRUE,60,10,41,'2026-01-02',?)
                    """, probe.probeId(), probe.agentId(), probe.agentId(), script);
            jdbc.update("""
                    INSERT INTO ai_ops_rule_instance(rule_id,plan_id,agent_id,generation,probe_id,rule_version,status)
                    VALUES(?,19,?,7,?,1,'ACTIVE')
                    """, id, probe.agentId(), probe.probeId());
        }
        jdbc.update("""
                INSERT INTO ai_ops_collector_consent(rule_id,plan_id,plan_version,pending_task_id,rule_fingerprint,probes_json)
                VALUES(?,19,1,?,?,?)
                """, id, "task-" + id, MonitorProbeEvidenceVerifier.sha256(store.json(frozen)), store.json(probes));
        var decision = new DispatchConfirmation();
        decision.setId("approval-" + id);
        decision.setPendingTaskId("task-" + id);
        decision.setSource(AiOpsCollectorApprovals.SOURCE);
        decision.setSubmittedBy(41L);
        decision.setSubmittedUsername("owner");
        decision.setCreatedAt(LocalDateTime.of(2026, 1, 2, 0, 0));
        decision.setExpiresAt(decision.getCreatedAt().plusHours(1));
        decision.setStatus("approved");
        decision.setDecidedAt(decision.getCreatedAt().plusMinutes(1));
        decision.setDecidedBy(41L);
        decision.setScriptType("shell");
        decision.setFinalScript(script);
        decision.setScriptPreview(script);
        decision.setRiskLevel("HIGH");
        decision.setTimeoutSeconds(10);
        decision.setTargetsJson(store.json(probes.stream()
                .map(p -> new TaskTargetSnapshot.Target(p.agentId(), p.generation())).toList()));
        decision.setIntentHmac(signatures.sign(decision));
        return decision;
    }

    @Test
    void clusterValidationChecksTheWholeNormalizedSetAndRejectsPartialResults() {
        var clusters = mock(ClusterRepository.class);
        var targets = mock(AiOpsTargets.class);
        when(targets.actorActive(41)).thenReturn(true);
        var plans = new AiOpsPlans(store, targets, clusters, null, null, null, null);
        var cluster = new Cluster();
        cluster.setId(9L);
        when(clusters.findAllById(List.of(9L, 10L))).thenReturn(List.of(cluster));
        for (var ids : List.of(List.of("9", "09", "10"), List.of("9", "-1"), List.of("bad"))) {
            var input = new PlanInput("watch", "uptime", "cluster", ids, List.of(), true, false, List.of(), null, null, null);
            assertThatThrownBy(() -> plans.create(41, input)).hasMessage("AI_OPS_CLUSTER_NOT_FOUND");
        }
        verify(clusters).findAllById(List.of(9L, 10L));
        verifyNoMoreInteractions(clusters);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_plan", Long.class)).isZero();
    }

    @Test
    void configuredNetworkLinksKeepPlanOrderGenerationAndScopeAndAreReadAgainOnTheNextCall() {
        var definition = new PlanInput("watch", "uptime", "agent", List.of("host"), List.of(5L, 2L, 4L, 1L, 3L, 6L),
                true, false, List.of(), null, null, null);
        jdbc.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(19,41,1,'ops',?,TRUE)",
                store.json(definition));
        jdbc.update("""
                INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked,agent_id,generation) VALUES
                (19,1,1,TRUE,'host',7),(19,2,1,TRUE,'host',6),(19,3,1,FALSE,'host',7),
                (19,4,1,TRUE,NULL,NULL),(19,5,1,TRUE,'host',7),(20,6,1,TRUE,'host',7)
                """);
        var sessions = mock(AiOpsSessionAccess.class);
        var context = new AiToolContext(41L, null, "ops_config_test", new AiToolContext.Global());
        var tools = new AiOpsSessionTools(sessions, store, null, null, null, null, null);
        var reader = tools.new ConfigRead(context);
        var plan = store.plan(19, false);
        when(sessions.require(context, false)).thenReturn(new AiOpsSessionAccess.Scope(plan, null,
                context.executionMode(), true, Map.of("host", 7L), List.of(), null));
        queries.set(0);
        assertThat(reader.describeOpsPlan().linkedProbeIds()).containsExactly(5L, 1L);
        assertThat(queries.get()).isOne();
        jdbc.update("UPDATE ai_ops_network_probe SET linked=FALSE WHERE probe_id=5");
        assertThat(reader.describeOpsPlan().linkedProbeIds()).containsExactly(1L);
        assertThatThrownBy(() -> reader.readOpsNetworkProbe(5)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        when(sessions.require(context, false)).thenReturn(new AiOpsSessionAccess.Scope(plan, null,
                context.executionMode(), false, Map.of(), List.of(), null));
        assertThat(reader.describeOpsPlan().linkedProbeIds()).containsExactly(2L, 4L, 1L);
        jdbc.update("UPDATE ai_ops_plan SET version=2 WHERE id=19");
        assertThat(reader.describeOpsPlan().linkedProbeIds()).isEmpty();
        assertThatThrownBy(() -> reader.readOpsNetworkProbe(1)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }

    @Test
    void ownedMonitorsCheckCurrentProbeOwnerVersionDestinationAndAccountInTheListQuery() {
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(41,'ops','unused','USER',1)");
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                VALUES(19,41,1,'ops','{"enabled":true,"networkTargets":["db.example:123"]}',TRUE)
                """);
        jdbc.batchUpdate("""
                INSERT INTO monitor_probe(id,name,kind,target,config_json,enabled,managed,interval_seconds,timeout_seconds,
                    created_by,version) VALUES(?,'tcp','TCP','db.example','{"port":123}',TRUE,TRUE,60,10,41,1)
                """, IntStream.rangeClosed(1, 10).mapToObj(id -> new Object[] {id}).toList());
        jdbc.update("""
                INSERT INTO ai_ops_native_monitor(probe_id,plan_id,version,probe_version,endpoint,definition_json)
                SELECT id,19,1,1,'db.example:123','{}' FROM monitor_probe
                """);
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) SELECT 19,id,1,TRUE FROM monitor_probe");
        jdbc.update("INSERT INTO ai_ops_signal_state(plan_id,probe_id,plan_version) SELECT 19,id,1 FROM monitor_probe");
        jdbc.update("UPDATE monitor_probe SET version=2 WHERE id=2");
        jdbc.update("UPDATE monitor_probe SET config_json='{\"port\":124}' WHERE id=3");
        jdbc.update("UPDATE monitor_probe SET target='other.example' WHERE id=4");
        jdbc.update("UPDATE monitor_probe SET enabled=FALSE WHERE id=5");
        jdbc.update("UPDATE ai_ops_signal_state SET plan_version=2 WHERE probe_id=6");
        jdbc.update("UPDATE ai_ops_native_monitor SET plan_id=20 WHERE probe_id=7");
        jdbc.update("UPDATE monitor_probe SET created_by=42 WHERE id=8");
        jdbc.update("UPDATE ai_ops_network_probe SET linked=FALSE WHERE probe_id=9");
        var targets = mock(AiOpsTargets.class);
        when(targets.actorActive(41)).thenReturn(true);
        var monitors = new AiOpsNativeMonitors(store, null, targets, new AiOpsIncidentContext(store, targets),
                new AiOpsNativeMonitorAccess(store), null, null, null);
        queries.set(0);
        assertThat(monitors.list(19, null)).extracting(PlanMonitor::probeId, PlanMonitor::triggerEligible)
                .containsExactly(tuple(1L, true), tuple(2L, false), tuple(3L, false), tuple(4L, false),
                        tuple(5L, false), tuple(6L, false), tuple(10L, true));
        assertThat(queries.get()).isEqualTo(2);
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=41");
        assertThat(monitors.list(19, null)).extracting(PlanMonitor::triggerEligible).containsOnly(false);
    }
}
