package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiSessionWorkspaceService;
import com.easyshell.server.ai.service.ChatContinuationWaitingEvent;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.HostPermissionQueryService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiOpsPipelineTest {
    private static final long ACTOR = 1L;
    private static final ActiveUser USER = new ActiveUser(ACTOR, "operator");
    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 12, 8, 0);
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AiOpsStore store;
    private AiOpsTargets targets;
    private AiOpsController api;
    private AiOpsRuleReconciler reconciler;
    private AiOpsIncidents incidents;
    private AiOpsIncidentContext context;
    private AiOpsSessionTools tools;
    private AiOpsSessionWorker worker;
    private MonitorProbeService monitor;
    private AiChatService chat;
    private ChatModelFactory models;
    private ClusterAgentRepository members;
    private HostIdentityService identities;
    private HostAclService acl;

    @BeforeEach
    void setup() {
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        store = new AiOpsStore(jdbc, new ObjectMapper().findAndRegisterModules());
        members = mock(ClusterAgentRepository.class);
        identities = new HostIdentityService(jdbc, mock(AgentRepository.class));
        acl = mock(HostAclService.class);
        var users = mock(UserRepository.class);
        var user = new User();
        user.setStatus(1);
        when(users.findById(ACTOR)).thenReturn(Optional.of(user));
        var permissions = new HostPermissionQueryService(new LiteUserAccess(users), jdbc);
        targets = new AiOpsTargets(members, acl, permissions, users, jdbc);
        var clusters = mock(ClusterRepository.class);
        when(clusters.existsById(9L)).thenReturn(true);
        monitor = mock(MonitorProbeService.class);
        var monitorProvider = provider(MonitorProbeService.class, monitor);
        context = new AiOpsIncidentContext(store, targets);
        incidents = new AiOpsIncidents(store, targets, context, new AiOpsFaultGroups(store));
        var access = new AiOpsSessionAccess(store, targets, context);
        var decisions = new MonitorSourceDecisions(store, targets, access, new MonitorPassiveSources(store),
                new MonitorTriggerCommands(store, targets));
        var nativeMonitors = new AiOpsNativeMonitors(store, access, targets, context,
                new AiOpsNativeMonitorAccess(store), monitorProvider, tx, decisions);
        reconciler = new AiOpsRuleReconciler(store, targets, monitorProvider, tx, nativeMonitors);
        chat = mock(AiChatService.class);
        models = mock(ChatModelFactory.class);
        when(models.resolveModel(null, null)).thenReturn(new ChatModelFactory.ResolvedModel(null, "fake", "fake"));
        var sessions = mock(AiChatSessionRepository.class);
        var sessionRows = new HashMap<String, AiChatSession>();
        when(sessions.findById(anyString())).thenAnswer(call -> Optional.ofNullable(sessionRows.get(call.getArgument(0))));
        when(sessions.saveAndFlush(any(AiChatSession.class))).thenAnswer(call -> {
            AiChatSession row = call.getArgument(0);
            sessionRows.put(row.getId(), row);
            return row;
        });
        var chatSessions = new AiOpsChatSessions(sessions, mock(AiSessionWorkspaceService.class));
        var plans = new AiOpsPlans(store, targets, clusters, acl, reconciler, chatSessions);
        var rules = new AiOpsRules(store, plans, targets, reconciler, access, monitorProvider,
                mock(AiOpsCollectorApprovals.class), decisions);
        api = new AiOpsController(plans, incidents, rules, nativeMonitors);
        tools = new AiOpsSessionTools(access, store, rules, incidents, context, nativeMonitors, decisions);
        worker = new AiOpsSessionWorker(store, targets, context, chatSessions,
                new ChatRunRepository(jdbc), models, provider(AiChatService.class, chat), tx);
    }

    @Test
    void atomicNetworkEdgeTracksTrendAndRecoveryWithoutInferringAnExecutionTarget() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        Plan plan = tx.execute(status -> api.create(plan(null, List.of(), List.of(probe)), USER).getData());
        sample(probe, 0, 200, BASE.minusMinutes(17));
        sample(probe, 0, 200, BASE.minusMinutes(3));
        var rollbackMark = new IllegalStateException("test rollback");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            sample(probe, 0, 503, BASE);
            assertThat(incidents.list(plan.id(), null, 100)).hasSize(1);
            throw rollbackMark;
        })).isSameAs(rollbackMark);
        assertThat(incidents.list(plan.id(), null, 100)).isEmpty();
        assertThat(store.jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start WHERE incident_id IS NOT NULL", Long.class))
                .isZero();

        MonitorObservation first = sample(probe, 0, 503, BASE);
        tx.executeWithoutResult(status -> incidents.observe(first));
        Incident initial = incidents.list(plan.id(), null, 100).get(0);
        assertThat(initial.trend().samples()).isEqualTo(2);
        assertThat(initial.trend().min()).isEqualTo(200);
        assertThat(initial.trend().max()).isEqualTo(503);
        assertThat(initial.hostId()).isNull();
        assertThat(initial.observationAgentId()).isEqualTo("vantage");
        assertThat(context.findBySession(initial.sessionId()).orElseThrow().agentId()).isNull();
        assertThat(incidents.list(plan.id(), "vantage", 100)).isEmpty();

        sample(probe, 0, 508, BASE.plusMinutes(2));
        assertThat(incidents.detail(initial.id()).latest().value()).isEqualTo(503);
        assertThat(context.findBySession(initial.sessionId()).orElseThrow().latest().value()).isEqualTo(508);
        sample(probe, 0, 502, BASE.plusMinutes(5));
        assertThat(incidents.detail(initial.id()).trend().durationSeconds()).isEqualTo(300);
        assertThat(incidents.detail(initial.id()).trend().max()).isEqualTo(508);
        assertThat(incidents.list(plan.id(), null, 100)).hasSize(1);
        sample(probe, 0, 200, BASE.plusMinutes(6));
        assertThat(incidents.detail(initial.id()).status()).isEqualTo("RECOVERED");
        assertThat(context.findBySession(initial.sessionId()).orElseThrow().active()).isFalse();

        sample(probe, 0, 503, BASE.plusMinutes(7));
        Incident repeated = incidents.list(plan.id(), null, 100).get(0);
        assertThat(repeated.sessionId()).isNotEqualTo(initial.sessionId());
        assertThat(repeated.previousSessionId()).isEqualTo(initial.sessionId());
        assertThat(incidents.list(plan.id(), null, 100)).hasSize(2);

        jdbc.update("UPDATE monitor_probe SET version=1 WHERE id=?", probe);
        sample(probe, 0, 500, BASE.plusMinutes(8));
        assertThat(incidents.list(plan.id(), null, 100)).hasSize(2);
        sample(probe, 1, 502, BASE.plusMinutes(9));
        Incident newVersion = incidents.list(plan.id(), null, 100).get(0);
        assertThat(incidents.detail(repeated.id()).status()).isEqualTo("RETIRED");
        assertThat(newVersion.previousSessionId()).isNull();
        var page = incidents.page(plan.id(), null, null, null, 2, 1);
        assertThat(page.counts()).containsEntry("FIRING", 1L).containsEntry("RETIRED", 1L).containsEntry("RECOVERED", 1L);
        assertThat(page.items()).extracting(Incident::id).containsExactly(repeated.id());
        var recovered = incidents.page(plan.id(), null, null, "RECOVERED", 2, 1);
        assertThat(recovered.counts()).isEqualTo(page.counts());
        assertThat(recovered.page()).isOne();
        assertThat(recovered.items()).extracting(Incident::id).containsExactly(initial.id());
        jdbc.update("DELETE FROM monitor_metric_point WHERE probe_id=?", probe);
        jdbc.update("DELETE FROM monitor_probe_run WHERE probe_id=?", probe);
        assertThat(incidents.detail(initial.id()).trigger().value()).isEqualTo(503);
        assertThat(incidents.detail(initial.id()).recovery().value()).isEqualTo(200);
    }

    @Test
    void manualPlanDoesNotStartConfigurationOnSaveOrEnableButStillInvestigatesItsLinkedMonitor() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        var input = new PlanInput("Manual plan", "Investigate 5xx", null, List.of(), List.of(probe),
                true, false, List.of(), null, null, null, null, false);
        Plan plan = tx.execute(status -> api.create(input, USER).getData());
        assertThat(plan.autoConfigure()).isFalse();
        assertThat(plan.configuration()).isNull();

        var paused = new PlanInput(plan.name(), plan.objective(), null, List.of(), List.of(probe),
                false, false, List.of(), null, null, null);
        tx.execute(status -> api.update(plan.id(), paused, USER).getData());
        var resumed = new PlanInput(plan.name(), plan.objective(), null, List.of(), List.of(probe),
                true, false, List.of(), null, null, null, List.of("https://external.example/health"));
        Plan updated = tx.execute(status -> api.update(plan.id(), resumed, USER).getData());
        assertThat(updated.autoConfigure()).isFalse();
        assertThat(updated.configuration()).isNull();
        assertThat(store.latestConfiguration(plan.id())).isEmpty();

        sample(probe, 0, 503, BASE);
        assertThat(incidents.list(plan.id(), null, 10)).singleElement()
                .satisfies(incident -> assertThat(incident.sessionId()).startsWith("ops_incident_"));

        Start requested = tx.execute(status -> api.run(plan.id(), USER).getData());
        assertThat(requested.sessionId()).startsWith("ops_config_");
        assertThat(api.plan(plan.id(), USER).getData().autoConfigure()).isFalse();
    }

    @Test
    void retainedAutomaticCallbacksCannotReadWriteOrTrialAcrossAPauseAndResume() {
        host("a", 1);
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a"));
        when(acl.isActiveGeneration(ACTOR, "a", 1)).thenReturn(true);
        var plan = tx.execute(s -> api.create(new PlanInput("Automatic", "Watch disk and latency", "agent",
                List.of("a"), List.of(), true, false, List.of(), null, null, null,
                List.of("https://external.example/health")), USER).getData());
        String session = plan.initializationSessionId();
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='setup' WHERE session_id=?", session);
        var actor = new AiToolContext(ACTOR, null, session, new AiToolContext.Global());
        var retained = Arrays.stream(tools.operationsCallbacks(actor))
                .collect(Collectors.toMap(c -> c.getToolDefinition().name(), c -> c));
        assertThat(retained.get("describeOpsPlan").call("{}")).contains("Watch disk and latency");
        assertThat(tx.execute(s -> api.run(plan.id(), USER).getData()).sessionId()).isEqualTo(session);
        var draft = new RuleInput("root", "DISK_ROOT_PERCENT", "GT", 80., 60, 10, false, "Watch usage", "a");
        var calls = Map.of("describeOpsPlan", "{}", "listOpsNetworkMonitors", "{}",
                "createOpsRule", store.json(Map.of("rule", draft)), "tryOpsRule", "{\"ruleId\":1,\"agentId\":\"a\"}");
        var commands = new MonitorTriggerCommands(store, targets);
        for (boolean enabled : List.of(false, true)) {
            tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), enabled ? 2 : 1, enabled));
            assertThat(names(session, ACTOR, ChatExecutionMode.BUILD)).isEmpty();
            calls.forEach((name, args) -> assertThatThrownBy(() ->
                    tx.executeWithoutResult(s -> retained.get(name).call(args)))
                    .as(name).hasRootCauseMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE"));
            assertThat(api.configuration(session, USER).getData().approvals()).isNull();
        }
        verifyNoInteractions(monitor);
        var manual = tx.execute(s -> api.run(plan.id(), USER).getData());
        assertThat(manual.sessionId()).isNotEqualTo(session);
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='explicit' WHERE session_id=?", manual.sessionId());
        tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), 3, false));
        assertThat(tx.execute(s -> api.run(plan.id(), USER).getData()).sessionId()).isEqualTo(manual.sessionId());
        var explicit = new AiToolContext(ACTOR, null, manual.sessionId(), new AiToolContext.Global());
        assertThat(tools.new ConfigRead(explicit).describeOpsPlan().hosts()).containsEntry("a", 1L);
        when(monitor.createManaged(eq(ACTOR), any())).thenAnswer(call -> managedProbe(call.getArgument(1), 1));
        var rule = tx.execute(s -> tools.new RuleWrite(explicit).createOpsRule(draft));
        assertThat(rule.instances()).extracting(Instance::agentId).containsExactly("a");
    }

    @Test
    void wakeChangesLeaveWaitingAutomaticSetupInHistoryAndAllowFreshExplicitSetup() {
        var plan = managedPlan();
        var commands = new MonitorTriggerCommands(store, targets);
        String session = plan.initializationSessionId();
        jdbc.update("UPDATE ai_ops_start SET status='WAITING',run_id='automatic' WHERE session_id=?", session);
        assertThat(api.plan(plan.id(), USER).getData().configuration().status()).isEqualTo("WAITING");

        var historical = new Start(session, "automatic", "CANCELLED", "AI_OPS_PLAN_CHANGED");
        for (boolean enabled : List.of(false, true)) {
            tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), enabled ? 2 : 1, enabled));
            var detail = api.plan(plan.id(), USER).getData();
            assertThat(detail.status()).isEqualTo("CANCELLED");
            assertThat(detail.initializationSessionId()).isEqualTo(session);
            assertThat(detail.configuration()).isEqualTo(historical);
            assertThat(api.plans(USER).getData()).extracting(Plan::configuration).containsExactly(historical);
            assertThat(api.configuration(session, USER).getData().configuration()).isEqualTo(historical);
        }
        assertThat(store.start(session).orElseThrow().status()).isEqualTo("WAITING");

        var explicit = tx.execute(s -> api.run(plan.id(), USER).getData());
        assertThat(explicit.sessionId()).isNotEqualTo(session);
        jdbc.update("UPDATE ai_ops_start SET status='WAITING',run_id='explicit' WHERE session_id=?", explicit.sessionId());
        tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), 3, false));
        var waiting = new Start(explicit.sessionId(), "explicit", "WAITING", null);
        assertThat(api.plans(USER).getData()).extracting(Plan::configuration).containsExactly(waiting);
        assertThat(api.plan(plan.id(), USER).getData().configuration()).isEqualTo(waiting);
        assertThat(tx.execute(s -> api.run(plan.id(), USER).getData()).sessionId()).isEqualTo(explicit.sessionId());
        assertThat(api.configuration(session, USER).getData().configuration()).isEqualTo(historical);
    }

    @Test
    void aWaitingCollectorCannotRegainAutomaticApprovalAfterResumeButAnExplicitSessionCanStillApprove() {
        var plan = managedPlan();
        tx.executeWithoutResult(s -> api.approvals(plan.id(), new ApprovalSettings(plan.version(), List.of("LOW")), USER));
        var commands = new MonitorTriggerCommands(store, targets);
        var confirmations = mock(DispatchConfirmationService.class);
        var approvals = new AiOpsAutoApproval(store, provider(DispatchConfirmationService.class, confirmations));
        String session = plan.initializationSessionId();
        var request = pendingCollector(plan, session, "automatic", 1);
        var source = DispatchSource.chatSession(session, null);
        boolean initial = tx.execute(s -> approvals.allows(request, source));
        assertThat(initial).isTrue();
        for (boolean enabled : List.of(false, true)) {
            tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), enabled ? 2 : 1, enabled));
            approvals.waiting(new ChatContinuationWaitingEvent(session, ACTOR, "RISK_CONFIRMATION", "automatic"));
            approvals.reconcile();
            boolean allowed = tx.execute(s -> approvals.allows(request, source));
            assertThat(allowed).isFalse();
        }
        verifyNoInteractions(confirmations);
        assertThat(store.start(session).orElseThrow().status()).isEqualTo("WAITING");
        tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), 3, false));
        var manual = tx.execute(s -> api.run(plan.id(), USER).getData());
        assertThat(manual.sessionId()).isNotEqualTo(session);
        var personal = pendingCollector(plan, manual.sessionId(), "explicit", 2);
        var explicit = DispatchSource.chatSession(manual.sessionId(), null);
        boolean allowed = tx.execute(s -> approvals.allows(personal, explicit));
        assertThat(allowed).isTrue();
        assertThat(api.configuration(manual.sessionId(), USER).getData().approvals().levels()).containsExactly("LOW");
        approvals.waiting(new ChatContinuationWaitingEvent(manual.sessionId(), ACTOR, "RISK_CONFIRMATION", "explicit"));
        verify(confirmations).confirmForOpsPlan("explicit", ACTOR);
        tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), 4, true));
        approvals.reconcile();
        verify(confirmations, times(2)).confirmForOpsPlan("explicit", ACTOR);
        verifyNoMoreInteractions(confirmations);
    }

    private DispatchConfirmation pendingCollector(Plan plan, String session, String task, long ruleId) {
        jdbc.update("UPDATE ai_ops_start SET status='WAITING',run_id=? WHERE session_id=?", "run-" + task, session);
        jdbc.update("INSERT INTO task(id,name,status,timeout_seconds,created_by) VALUES(?,'test',0,60,?)", task, ACTOR);
        jdbc.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,expires_at)
                VALUES(?,?,?,'operator','ai_ops_collector','shell','echo test','[]','echo test',
                    60,'test','LOW','pending',CURRENT_TIMESTAMP(6),TIMESTAMPADD(MINUTE,10,CURRENT_TIMESTAMP(6)))
                """, "confirm-" + task, task, ACTOR);
        jdbc.update("""
                INSERT INTO ai_ops_collector_consent(rule_id,plan_id,plan_version,pending_task_id,rule_fingerprint,probes_json)
                VALUES(?,?,?,?,'test','[]')
                """, ruleId, plan.id(), plan.version(), task);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES(?,?,?,?,'MAIN','RISK_CONFIRMATION',?,'call','createOpsRule','WAITING','test',
                    TIMESTAMPADD(MINUTE,10,CURRENT_TIMESTAMP(6)))
                """, "wait-" + task, session, ACTOR, "run-" + task, task);
        var request = new DispatchConfirmation();
        request.setPendingTaskId(task);
        request.setSubmittedBy(ACTOR);
        request.setRiskLevel("LOW");
        return request;
    }

    @Test
    void workerBindsBeforeModelToolsAndReconcilesCrashWindows() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        long another = networkProbe("HTTP", "https://external.example/another");
        Plan plan = tx.execute(status -> api.create(plan(null, List.of(), List.of(probe, another)), USER).getData());
        var trigger = sample(probe, 0, 503, BASE);
        String investigation = incidents.list(plan.id(), null, 10).get(0).sessionId();
        doAnswer(call -> {
            AiChatRequest request = call.getArgument(0);
            String sid = request.getSessionId();
            String run = "run-" + (sid.equals(investigation) ? "incident" : "config");
            persistRun(sid, run, "RUNNING", false);
            assertThat(store.start(sid).orElseThrow().status()).isEqualTo("STARTING");
            BiConsumer<String, String> bind = call.getArgument(3);
            bind.accept(run, sid);
            jdbc.update("""
                    INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id)
                    VALUES(?,?,?,'RUNNING',?)
                    """, sid, sid, ACTOR, run);
            jdbc.update("""
                    INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                    VALUES(?,?,?,1,'RUNNING')
                    """, run, sid, sid);
            assertThat(store.start(sid).orElseThrow().runId()).isEqualTo(run);
            assertThat(names(sid, ACTOR, ChatExecutionMode.BUILD))
                    .containsExactlyInAnyOrder(sid.equals(investigation) ? new String[]{"readOpsIncident", "readOpsNetworkProbe"}
                            : new String[]{"describeOpsPlan", "readOpsNetworkProbe"});
            assertThat(names(sid, 88, ChatExecutionMode.BUILD)).isEmpty();
            return null;
        }).when(chat).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());
        worker.sweep();
        worker.sweep();
        verify(chat, times(2)).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());
        assertThat(tools.callbacks(new AiToolContext(ACTOR, null, "ordinary", new AiToolContext.Global()))).isEmpty();
        var reader = tools.new IncidentRead(new AiToolContext(ACTOR, null, investigation, new AiToolContext.Global()));
        assertThat(reader.readOpsIncident().linkedProbeIds()).containsExactly(probe);
        assertThat(reader.readOpsNetworkProbe(probe).runId()).isEqualTo(trigger.runId());
        assertThatThrownBy(() -> reader.readOpsNetworkProbe(another)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        jdbc.update("UPDATE monitor_probe SET version=1 WHERE id=?", probe);
        assertThatThrownBy(() -> reader.readOpsNetworkProbe(probe)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");

        jdbc.update("UPDATE ai_chat_run_snapshot SET finished=TRUE,status='INTERRUPTED' WHERE run_id='run-config'");
        jdbc.update("""
                UPDATE ai_chat_turn SET status='FAILED',last_error='INTERRUPTED',version=version+1
                WHERE session_id=?
                """, plan.initializationSessionId());
        worker.sweep();
        assertThat(store.start(plan.initializationSessionId()).orElseThrow().status()).isEqualTo("INTERRUPTED");
        Start interrupted = tx.execute(status -> api.run(plan.id(), USER).getData());
        jdbc.update("""
                UPDATE ai_ops_start SET status='STARTING', lease_until=?,claim_token='abandoned'
                WHERE session_id=?
                """, LocalDateTime.now().minusMinutes(1), interrupted.sessionId());
        persistRun(interrupted.sessionId(), "orphan-admission", "INTERRUPTED", true);
        worker.sweep();
        assertThat(store.start(interrupted.sessionId()).orElseThrow().error()).isEqualTo("AI_OPS_ADMISSION_INTERRUPTED");
        assertThat(store.start(interrupted.sessionId()).orElseThrow().runId()).isNull();
        verify(chat, times(2)).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());

        Start noModel = tx.execute(status -> api.run(plan.id(), USER).getData());
        when(models.resolveModel(null, null)).thenThrow(new BusinessException(400, "No model"));
        worker.sweep();
        assertThat(store.start(noModel.sessionId()).orElseThrow().error()).isEqualTo("AI_OPS_MODEL_UNAVAILABLE");
        verify(chat, times(2)).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());
    }

    @Test
    void anExplicitNetworkTargetQualifiesOnlyTheBoundActorAndLiveHostGeneration() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        long auxiliary = networkProbe("HTTP", "https://external.example/cause");
        long unbound = networkProbe("HTTP", "https://external.example/unbound");
        long unrelated = networkProbe("HTTP", "https://external.example/unrelated");
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a"));
        when(acl.activeGeneration(ACTOR, "a")).thenReturn(OptionalLong.of(7));
        when(acl.isActiveGeneration(ACTOR, "a", 7)).thenReturn(true);
        host("a", 7);
        var input = new PlanInput("Watch", "Investigate unavailability", "agent", List.of("a"), List.of(probe, auxiliary, unbound),
                true, false, List.of(), null, null, List.of(new NetworkBinding(probe, "a"), new NetworkBinding(auxiliary, "a")));
        long plan = tx.execute(status -> api.create(input, USER).getData().id());
        var cause = sample(auxiliary, 0, 200, BASE.minusMinutes(1));
        sample(probe, 0, 503, BASE);
        Incident row = incidents.list(plan, "a", 10).get(0);
        assertThat(row.observationAgentId()).isEqualTo("vantage");
        var binding = new AiOpsRepairScope.Binding(ACTOR, row.sessionId(), plan, row.id(), "a", 7);
        assertThat(context.resolveRepairScope(binding, true)).isEmpty();
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='bound-run' WHERE session_id=?", row.sessionId());
        assertThat(context.resolveRepairScope(binding, true)).get().satisfies(scope ->
                assertThat(scope.probeVersions()).containsExactlyInAnyOrderEntriesOf(Map.of(probe, 0L, auxiliary, 0L)));
        assertThat(context.resolveRepairScope(new AiOpsRepairScope.Binding(ACTOR, row.sessionId(), plan, row.id(),
                "vantage", 99), true)).isEmpty();

        var reader = tools.new IncidentRead(new AiToolContext(ACTOR, null, row.sessionId(), new AiToolContext.Global()));
        assertThat(reader.readOpsIncident().linkedProbeIds()).containsExactlyInAnyOrder(probe, auxiliary);
        assertThat(reader.readOpsNetworkProbe(auxiliary).runId()).isEqualTo(cause.runId());
        assertThatThrownBy(() -> reader.readOpsNetworkProbe(unbound)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        assertThatThrownBy(() -> reader.readOpsNetworkProbe(unrelated)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");

        sample(probe, 0, 200, BASE.plusMinutes(1));
        assertThat(context.resolveRepairScope(binding, true)).isEmpty();
        assertThat(context.resolveRepairScope(binding, false)).isPresent();
        jdbc.update("UPDATE ai_ops_start SET status='INTERRUPTED' WHERE session_id=?", row.sessionId());
        assertThat(context.resolveRepairScope(binding, false)).isPresent();
        when(acl.isActiveGeneration(ACTOR, "a", 7)).thenReturn(false);
        assertThat(context.resolveRepairScope(binding, false)).isEmpty();
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED' WHERE session_id=?", row.sessionId());
        assertThatThrownBy(() -> reader.readOpsNetworkProbe(auxiliary)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }

    @Test
    void linkedMonitorsReportCurrentInvestigationEligibilityAcrossDynamicClusterChanges() {
        long bound = networkProbe("HTTP", "https://external.example/bound");
        long website = networkProbe("HTTP", "https://external.example/unbound");
        var member = member("a");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'a')");
        when(members.findByAgentId("a")).thenReturn(List.of(member));
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a"));
        when(acl.activeGeneration(ACTOR, "a")).thenReturn(OptionalLong.of(7));
        when(acl.isActiveGeneration(ACTOR, "a", 7)).thenReturn(true);
        host("a", 7);
        var input = new PlanInput("Watch", "Investigate unavailability", "cluster", List.of("9"), List.of(bound, website),
                true, false, List.of(), null, null, List.of(new NetworkBinding(bound, "a")));
        long plan = tx.execute(status -> api.create(input, USER).getData().id());
        assertThat(api.monitors(plan).getData()).extracting(PlanMonitor::triggerEligible).containsExactly(true, true);

        when(members.findByAgentId("a")).thenReturn(List.of());
        assertThat(api.monitors(plan).getData())
                .extracting(PlanMonitor::probeId, PlanMonitor::enabled, PlanMonitor::triggerEligible)
                .containsExactly(tuple(bound, true, false), tuple(website, true, true));
        sample(bound, 0, 503, BASE);
        sample(website, 0, 503, BASE);
        assertThat(incidents.list(plan, null, 10)).extracting(Incident::probeId).containsExactly(website);

        when(members.findByAgentId("a")).thenReturn(List.of(member));
        when(acl.isActiveGeneration(ACTOR, "a", 7)).thenReturn(false);
        assertThat(api.monitors(plan).getData())
                .extracting(PlanMonitor::probeId, PlanMonitor::enabled, PlanMonitor::triggerEligible)
                .containsExactly(tuple(bound, true, false), tuple(website, true, true));
    }

    @Test
    void aiReusesAnExactOwnedEndpointWithoutEditingTheMonitorOrFollowingItsNextRevision() {
        String target = "https://external.example/health";
        long matching = networkProbe("HTTP", target);
        long overridden = networkProbe("HTTP", target);
        jdbc.update("UPDATE monitor_probe SET config_json=? WHERE id=?",
                "{\"url\":\"https://different.example/health\"}", overridden);
        networkProbe("HTTP", "https://external.example/private");
        Plan plan = tx.execute(status -> api.create(new PlanInput("Availability", "Investigate HTTP errors", null,
                List.of(), List.of(), true, false, List.of(), null, null, null, List.of(target)), USER).getData());
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='reuse-config' WHERE session_id=?",
                plan.initializationSessionId());
        var scope = new AiToolContext(ACTOR, "ai-ops", plan.initializationSessionId(), new AiToolContext.Global());
        var reader = tools.new ReuseRead(scope);
        var writer = tools.new ReuseWrite(scope);
        assertThat(reader.findReusableOpsNetworkMonitors()).extracting(AiOpsNativeMonitors.ReusableMonitor::probeId)
                .containsExactly(matching);
        assertThatThrownBy(() -> tx.execute(status -> writer.reuseOpsNetworkMonitor(overridden, 0)))
                .hasMessage("AI_OPS_NATIVE_MONITOR_SCOPE_UNAVAILABLE");
        long earlier = store.insert("""
                INSERT INTO monitor_probe_run(probe_id,status,started_at,probe_version,trusted)
                VALUES(?,'RUNNING',?,0,FALSE)
                """, matching, BASE.minusSeconds(1));
        tx.executeWithoutResult(status -> writer.reuseOpsNetworkMonitor(matching, 0));
        assertThat(jdbc.queryForObject("SELECT after_run_id FROM ai_ops_signal_state WHERE plan_id=? AND probe_id=?",
                Long.class, plan.id(), matching)).isEqualTo(earlier);
        tx.executeWithoutResult(s -> incidents.observe(new MonitorObservation(matching, 0, earlier, "HTTP", target,
                null, null, BASE, null, Map.of("status_code", new Metric("status_code", 503., "code")))));
        assertThat(incidents.list(plan.id(), null, 10)).isEmpty();
        assertThat(api.plan(plan.id(), USER).getData().probeIds()).isEmpty();
        sample(matching, 0, 503, BASE);
        assertThat(incidents.list(plan.id(), null, 10)).singleElement()
                .satisfies(incident -> assertThat(incident.agentId()).isNull());
        jdbc.update("UPDATE monitor_probe SET version=1 WHERE id=?", matching);
        sample(matching, 1, 200, BASE.plusMinutes(1));
        assertThat(incidents.list(plan.id(), null, 10)).singleElement()
                .satisfies(incident -> assertThat(incident.status()).isEqualTo("FIRING"));
        reconciler.reconcile(plan.id());
        sample(matching, 1, 503, BASE.plusMinutes(2));
        assertThat(incidents.list(plan.id(), null, 10)).singleElement()
                .satisfies(incident -> assertThat(incident.status()).isEqualTo("RETIRED"));
    }

    @Test
    void legacyNetworkCreationRedirectsToMetricSubscriptionAndCannotAlsoAttachTheDefaultCondition() {
        String target = "https://external.example/health";
        long probe = networkProbe("HTTP", target);
        var plan = tx.execute(status -> api.create(new PlanInput("Availability", "Observe latency", null,
                List.of(), List.of(), true, false, List.of(), null, null, null, List.of(target)), USER).getData());
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='source-config' WHERE session_id=?",
                plan.initializationSessionId());
        var actor = new AiToolContext(ACTOR, null, plan.initializationSessionId(), new AiToolContext.Global());
        var request = new NativeMonitorInput("Latency", "HTTP", target, "response_ms", "GT", 200., 60, 10, "slow");
        assertThatThrownBy(() -> tx.execute(s -> api.createMonitor(plan.id(), request, USER)))
                .hasMessage("MONITOR_SOURCE_REUSABLE");
        var input = new MonitorSourceDecisions.Input("latency", null, null, "network", target, "HTTP",
                null, 60, "ms", 10, null, null, "Latency", "response_ms", "GT", 200., 1, null, 1, true);
        var attached = tx.execute(s -> tools.new SourceWrite(actor).subscribeOpsMonitorSource(input));
        assertThat(attached.items()).singleElement().satisfies(item -> assertThat(item.probeId()).isEqualTo(probe));
        assertThat(tools.new ReuseRead(actor).findReusableOpsNetworkMonitors()).isEmpty();
        assertThatThrownBy(() -> tx.execute(s -> tools.new ReuseWrite(actor).reuseOpsNetworkMonitor(probe, 0)))
                .hasMessage("AI_OPS_NATIVE_MONITOR_SCOPE_UNAVAILABLE");
        assertThatThrownBy(() -> tools.new NativeWrite(actor).tryOpsNetworkMonitor(probe))
                .hasMessage("AI_OPS_NATIVE_MONITOR_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_network_probe", Long.class)).isZero();
        verifyNoInteractions(monitor);
    }

    @Test
    void partialCoverageKeepsTheMatchedHostOutOfThePrivateDraftAndRetainsTheTrialGate() {
        host("a", 1);
        host("b", 2);
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a", "b"));
        when(acl.isActiveGeneration(ACTOR, "a", 1)).thenReturn(true);
        when(acl.isActiveGeneration(ACTOR, "b", 2)).thenReturn(true);
        var plan = tx.execute(s -> api.create(plan("agent", List.of("a", "b"), List.of()), USER).getData());
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='partial' WHERE session_id=?",
                plan.initializationSessionId());
        var actor = new AiToolContext(ACTOR, null, plan.initializationSessionId(), new AiToolContext.Global());
        var writer = tools.new RuleWrite(actor);
        long manual = store.insert("""
                INSERT INTO monitor_probe(name,kind,target,target_agent_id,target_generation,script_content,
                    result_contract_json,interval_seconds,timeout_seconds,created_by,consume_shell_version)
                VALUES('existing','SHELL','a','a',1,?,?,60,10,?,1)
                """, AiOpsCollectors.script(rule(90)), "{\"metrics\":[{\"key\":\"value\",\"unit\":\"%\",\"jsonPath\":\"$\"}]}", ACTOR);
        var all = new RuleInput("root", "DISK_ROOT_PERCENT", "GT", 90., 60, 10, false, "scope", null);
        assertThatThrownBy(() -> tx.execute(s -> writer.createOpsRule(all))).hasMessage("MONITOR_SOURCE_REUSABLE");
        assertThatThrownBy(() -> tx.execute(s -> api.createRule(plan.id(), all, USER))).hasMessage("MONITOR_SOURCE_REUSABLE");
        verifyNoInteractions(monitor);
        var input = new MonitorSourceDecisions.Input("disk", null, null, "agent", "*", "SHELL",
                null, 60, "%", 10, null, "DISK_ROOT_PERCENT", "root", "value", "GT", 90., 1, null, 1, true);
        var result = tx.execute(s -> tools.new SourceWrite(actor).subscribeOpsMonitorSource(input));
        assertThat(result.items()).extracting(MonitorSourceDecisions.Item::agentId,
                MonitorSourceDecisions.Item::action, MonitorSourceDecisions.Item::probeId)
                .containsExactly(tuple("a", "REUSE", manual), tuple("b", "TRIAL_REQUIRED", null));
        assertThat(result.additionalTasksPerDay()).isEqualTo(1440);
        when(monitor.createManaged(eq(ACTOR), any())).thenAnswer(call -> managedProbe(call.getArgument(1), 2));
        var missing = new RuleInput("root", "DISK_ROOT_PERCENT", "GT", 90., 60, 10, false, "scope", "b");
        var draft = tx.execute(s -> writer.createOpsRule(missing));
        assertThat(draft.instances()).extracting(Instance::agentId).containsExactly("b");
        assertThat(tx.execute(s -> writer.createOpsRule(missing)).id()).isEqualTo(draft.id());
        verify(monitor).createManaged(eq(ACTOR), any());
        assertThatThrownBy(() -> tx.execute(s -> writer.setOpsRuleEnabled(draft.id(), true, "no trial")))
                .hasMessage("AI_OPS_RULE_TRIAL_REQUIRED");
        assertThatThrownBy(() -> writer.tryOpsRule(draft.id(), "a"))
                .hasMessage("AI_OPS_RULE_AGENT_REQUIRED_OR_UNAVAILABLE");
        verify(monitor, never()).runNow(manual);
    }

    @Test
    void aNewAiCollectorRequiresAHealthyCurrentTrialAndKeepsActualUnits() {
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a"));
        when(acl.isActiveGeneration(ACTOR, "a", 1)).thenReturn(true);
        host("a", 1);
        when(monitor.createManaged(eq(ACTOR), any())).thenAnswer(call -> {
            MonitorProbeService.ProbeInput input = call.getArgument(1);
            assertThat(input.resultContractJson()).contains("GiB");
            return managedProbe(input, 1);
        });
        when(monitor.updateManaged(anyLong(), any())).thenAnswer(call -> {
            long probeId = call.getArgument(0);
            jdbc.update("UPDATE monitor_probe SET version=1,enabled=TRUE WHERE id=?", probeId);
            var probe = new MonitorProbe();
            probe.setId(probeId);
            probe.setTargetGeneration(1L);
            return probe;
        });
        Plan plan = tx.execute(status -> api.create(plan("agent", List.of("a"), List.of()), USER).getData());
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='trial-config' WHERE session_id=?",
                plan.initializationSessionId());
        var scope = new AiToolContext(ACTOR, null, plan.initializationSessionId(), new AiToolContext.Global());
        var writer = tools.new RuleWrite(scope);
        var input = new RuleInput("Build cache", "DOCKER_BUILD_CACHE_RECLAIMABLE_GIB", "GT", 250.0,
                60, 10, false, "watch reclaimable cache", null);
        Rule rule = tx.execute(status -> writer.createOpsRule(input));
        assertThat(rule.unit()).isEqualTo("GiB");
        assertThatThrownBy(() -> tx.execute(status -> writer.setOpsRuleEnabled(rule.id(), true, "enable")))
                .hasMessage("AI_OPS_RULE_TRIAL_REQUIRED");
        long probe = writer.tryOpsRule(rule.id(), "a").probeId();
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,status,started_at,finished_at,probe_version,trusted,result_json)
                VALUES(?,'HEALTHY',?,?,0,FALSE,?)
                """, probe, BASE, BASE, "{\"value\":{\"key\":\"value\",\"value\":260,\"unit\":\"GiB\"}}");
        assertThat(tx.execute(status -> writer.setOpsRuleEnabled(rule.id(), true, "verified trial")).enabled()).isTrue();
        long run = store.insert("""
                INSERT INTO monitor_probe_run(probe_id,status,started_at,finished_at,probe_version,trusted)
                VALUES(?,'HEALTHY',?,?,1,TRUE)
                """, probe, BASE, BASE);
        tx.executeWithoutResult(status -> incidents.observe(new MonitorObservation(probe, 1, run, "SHELL", "a",
                "a", 1L, BASE, "{\"metric\":\"value\",\"threshold\":250,\"comparator\":\"GT\"}",
                Map.of("value", new Metric("value", 260., "GiB")))));
        assertThat(incidents.list(plan.id(), "a", 10)).singleElement().satisfies(incident ->
                assertThat(incident.trigger().unit()).isEqualTo("GiB"));
    }

    @Test
    void ruleInstancesFollowDynamicClusterMembershipAndKeepUserLockAndRevisionHistory() {
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a", "b"));
        host("a", 1);
        host("b", 2);
        when(acl.isActiveGeneration(ACTOR, "a", 1)).thenReturn(true);
        when(acl.isActiveGeneration(ACTOR, "b", 2)).thenReturn(true);
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'a')");
        when(members.findByAgentId("a")).thenReturn(List.of(member("a")));
        when(members.findByAgentId("b")).thenReturn(List.of(member("b")));
        when(monitor.createManaged(eq(ACTOR), any())).thenAnswer(call -> {
            MonitorProbeService.ProbeInput input = call.getArgument(1);
            long generation = identities.activeGeneration(input.targetAgentId()).orElseThrow();
            MonitorProbe created = managedProbe(input, generation);
            assertThat(input.scriptContent()).startsWith("df -P ");
            return created;
        });
        when(monitor.updateManaged(anyLong(), any())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            MonitorProbeService.ProbeInput input = call.getArgument(1);
            jdbc.update("UPDATE monitor_probe SET version=version+1,enabled=? WHERE id=?", input.enabled(), id);
            var row = new MonitorProbe();
            row.setId(id);
            row.setTargetGeneration(identities.activeGeneration(input.targetAgentId()).orElseThrow());
            return row;
        });
        doAnswer(call -> {
            jdbc.update("UPDATE monitor_probe SET enabled=FALSE,retired_at=CURRENT_TIMESTAMP WHERE id=?",
                    (Long) call.getArgument(0));
            return null;
        }).when(monitor).retireManaged(anyLong());

        Plan plan = tx.execute(status -> api.create(plan("cluster", List.of("9"), List.of()), USER).getData());
        long id = plan.id();
        Rule rule = tx.execute(status -> api.createRule(id, rule(70), USER).getData());
        assertThat(rule.instances()).extracting(Instance::agentId).containsExactly("a");
        long aProbe = rule.instances().get(0).probeId();
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='test-config' WHERE session_id=?",
                plan.initializationSessionId());
        AiToolContext scope = new AiToolContext(ACTOR, null, plan.initializationSessionId(), new AiToolContext.Global());
        assertThat(names(scope.sessionId(), ACTOR, ChatExecutionMode.PLAN)).doesNotContain("createOpsRule", "tryOpsRule");
        assertThat(names(scope.sessionId(), ACTOR, ChatExecutionMode.BUILD)).contains("createOpsRule", "tryOpsRule");
        tx.executeWithoutResult(status -> api.lockRule(id, rule.id(), new LockRule(true), USER));
        var update = Arrays.stream(tools.callbacks(scope).orElseThrow())
                .filter(callback -> "updateOpsRule".equals(callback.getToolDefinition().name())).findFirst().orElseThrow();
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> update.call(
                "{\"ruleId\":" + rule.id() + ",\"rule\":{\"name\":\"root\",\"collector\":\"DISK_ROOT_PERCENT\","
                        + "\"comparator\":\"GT\",\"threshold\":80,\"reason\":\"proposal\"}}")))
                .hasRootCauseMessage("AI_OPS_RULE_USER_LOCKED");
        Rule edited = tx.execute(status -> api.updateRule(id, rule.id(), rule(90), USER).getData());
        assertThat(edited.locked()).isTrue();
        Rule back = tx.execute(status -> api.rollbackRule(id, rule.id(), new RollbackRule(1L, "restore"), USER).getData());
        assertThat(back.threshold()).isEqualTo(70);
        assertThat(back.changes()).extracting(Change::action).containsExactly("ROLLBACK", "UPDATE", "LOCK", "CREATE");
        assertThat(api.runRule(id, rule.id(), new RunRule("a"), USER).getData().probeId()).isEqualTo(aProbe);
        verify(monitor).runNow(aProbe);

        jdbc.update("UPDATE cluster_agent SET agent_id='b' WHERE cluster_id=9 AND agent_id='a'");
        when(members.findByAgentId("a")).thenReturn(List.of());
        reconciler.reconcile(id);
        var changed = api.rule(id, rule.id(), USER).getData();
        assertThat(changed.instances()).extracting(Instance::status).containsExactly("RETIRED", "ACTIVE");
        verify(monitor).retireManaged(aProbe);
        long oldB = changed.instances().get(1).probeId();
        jdbc.update("UPDATE host_identity SET generation=3 WHERE agent_id='b'");
        reconciler.reconcile(id);
        Instance newB = api.rule(id, rule.id(), USER).getData().instances().get(1);
        assertThat(newB.generation()).isEqualTo(3);
        assertThat(newB.probeId()).isNotEqualTo(oldB);
        verify(monitor).retireManaged(oldB);

        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'a')");
        when(members.findByAgentId("a")).thenReturn(List.of(member("a")));
        reconciler.reconcile(id);
        var returned = api.rule(id, rule.id(), USER).getData().instances();
        assertThat(returned).extracting(Instance::status).containsExactly("ACTIVE", "ACTIVE");
        assertThat(returned.get(0).probeId()).isNotEqualTo(aProbe);
        assertThat(returned.get(1).probeId()).isEqualTo(newB.probeId());
    }

    @Test
    void overlappingClustersCountOnlyDistinctLiveIdentitiesAndRejectOverflowWithoutTruncating() {
        for (int i = 1; i <= 51; i++) {
            host("host-" + i, i);
            jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,?),(10,?)", "host-" + i, "host-" + i);
        }
        jdbc.update("UPDATE host_identity SET active=0 WHERE agent_id='host-51'");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('missing',1,1)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'missing')");
        var input = plan("cluster", List.of("9", "10"), List.of());
        assertThat(targets.generations(input, ACTOR)).hasSize(50).containsEntry("host-50", 50L)
                .doesNotContainKeys("host-51", "missing");
        assertThat(targets.generations(input, 999)).isEmpty();
        jdbc.update("UPDATE host_identity SET active=1 WHERE agent_id='host-51'");
        assertThatThrownBy(() -> targets.generations(input, ACTOR)).hasMessage("AI_OPS_TARGET_LIMIT");
    }

    @Test
    void relatedRulesAddEvidenceToAnExistingSessionAndEachFiringVersionMustRecover() {
        Plan plan = managedPlan();
        Rule anchor = tx.execute(s -> api.createRule(plan.id(), rule(70), USER).getData());
        Rule sibling = tx.execute(s -> api.createRule(plan.id(), rule(70), USER).getData());
        shellSample(anchor, "a", 0, 80., BASE);
        Incident initial = incidents.list(plan.id(), "a", 20).get(0);
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='setup' WHERE session_id=?",
                plan.initializationSessionId());
        var writer = tools.new RuleWrite(new AiToolContext(ACTOR, null, plan.initializationSessionId(), new AiToolContext.Global()));
        var linked = new RuleInput("root", "DISK_ROOT_PERCENT", "GT", 70.0, 60, 10, true,
                "Both rules describe the same fault", null, anchor.id());
        Rule linkedSibling = tx.execute(s -> writer.updateOpsRule(sibling.id(), linked));
        assertThat(linkedSibling.relatedRuleId()).isEqualTo(anchor.id());
        Rule newRule = tx.execute(s -> writer.createOpsRule(new RuleInput("new", "DISK_ROOT_PERCENT", "GT", 92.0,
                60, 10, false, "Additional evidence for the same fault", null, anchor.id())));
        assertThat(newRule.relatedRuleId()).isEqualTo(anchor.id());
        assertThatThrownBy(() -> tx.execute(s -> writer.updateOpsRule(anchor.id(), new RuleInput(
                "root", "DISK_ROOT_PERCENT", "GT", 70.0, 60, 10, true, "Invalid cycle", null, sibling.id()))))
                .hasMessage("AI_OPS_RELATED_RULE_INVALID");

        shellSample(sibling, "a", 0, 90., BASE.plusSeconds(30));
        assertThat(incidents.detail(initial.id()).relatedEvidence()).isEmpty();
        shellSample(linkedSibling, "a", 1, 90., BASE.plusMinutes(1));
        assertThat(incidents.list(plan.id(), "a", 20)).singleElement().satisfies(row -> {
            assertThat(row.sessionId()).isEqualTo(initial.sessionId());
            assertThat(row.relatedEvidence()).singleElement().satisfies(related -> {
                assertThat(related.ruleId()).isEqualTo(sibling.id());
                assertThat(related.latest().value()).isEqualTo(90);
            });
        });
        assertThatThrownBy(() -> tx.execute(s -> writer.updateOpsRule(sibling.id(), new RuleInput(
                "root", "DISK_ROOT_PERCENT", "GT", 70.0, 60, 10, true, "Detach", null, 0L))))
                .hasMessage("AI_OPS_RELATED_RULE_ACTIVE");

        shellSample(anchor, "a", 0, 65., BASE.plusMinutes(2));
        shellSample(linkedSibling, "a", 1, null, BASE.plusMinutes(3));
        assertThat(incidents.detail(initial.id()).status()).isEqualTo("FIRING");
        Rule revised = tx.execute(s -> api.updateRule(plan.id(), sibling.id(), rule(75), USER).getData());
        assertThat(revised.relatedRuleId()).isEqualTo(anchor.id());
        assertThat(incidents.detail(initial.id()).relatedEvidence()).extracting(RelatedEvidence::status)
                .containsExactly("UNVERIFIED");
        shellSample(revised, "a", 1, 40., BASE.plusMinutes(4));
        shellSample(revised, "a", 2, 40., BASE.plusMinutes(5));
        assertThat(incidents.detail(initial.id()).status()).isEqualTo("FIRING");
        shellSample(revised, "a", 2, 85., BASE.plusMinutes(6));
        assertThat(incidents.list(plan.id(), "a", 20)).hasSize(1);
        shellSample(revised, "a", 2, 40., BASE.plusMinutes(7));
        Incident recovered = incidents.detail(initial.id());
        assertThat(recovered.status()).isEqualTo("RECOVERED");
        assertThat(recovered.recovery().probeId()).isEqualTo(revised.instances().get(0).probeId());
        assertThat(recovered.relatedEvidence()).extracting(RelatedEvidence::status).containsExactly("RECOVERED");

        shellSample(anchor, "a", 0, 90., BASE.plusMinutes(6));
        assertThat(incidents.list(plan.id(), "a", 20)).hasSize(1);
        shellSample(revised, "a", 2, 90., BASE.plusMinutes(8));
        Incident recurrence = incidents.list(plan.id(), "a", 20).get(0);
        assertThat(recurrence.previousSessionId()).isEqualTo(initial.sessionId());
        assertThat(recurrence.sessionId()).isNotEqualTo(initial.sessionId());
        assertThat(incidents.list(plan.id(), "a", 20)).hasSize(2);
    }

    @Test
    void concurrentRelatedBreachesShareOneOutboxItemButUnrelatedRulesAndHostsDoNot() throws Exception {
        Plan plan = managedPlan();
        Rule anchor = tx.execute(s -> api.createRule(plan.id(), rule(70), USER).getData());
        Rule sibling = tx.execute(s -> api.createRule(plan.id(), new RuleInput("sibling", "DISK_ROOT_PERCENT", "GT",
                70.0, 60, 10, true, "Same fault", null, anchor.id()), USER).getData());
        Rule unrelated = tx.execute(s -> api.createRule(plan.id(), rule(70), USER).getData());
        Plan separate = tx.execute(s -> api.create(plan("agent", List.of("a"), List.of()), USER).getData());
        assertThatThrownBy(() -> tx.execute(s -> api.createRule(separate.id(), new RuleInput("invalid", "DISK_ROOT_PERCENT",
                "GT", 70.0, 60, 10, true, "Cross-plan link", null, anchor.id()), USER)))
                .hasMessage("AI_OPS_RULE_NOT_FOUND");
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var results = List.of(anchor, sibling).stream().map(rule -> workers.submit(() -> {
                ready.countDown();
                if (!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent sample start timed out");
                shellSample(rule, "a", 0, 90., BASE);
                return null;
            })).toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (var result : results) result.get(10, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        assertThat(incidents.list(plan.id(), "a", 20)).singleElement()
                .satisfies(row -> assertThat(row.relatedEvidence()).hasSize(1));
        Incident grouped = incidents.list(plan.id(), "a", 20).get(0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start WHERE plan_id=? AND incident_id IS NOT NULL",
                Integer.class, plan.id())).isEqualTo(1);
        shellSample(unrelated, "a", 0, 90., BASE.plusMinutes(1));
        shellSample(anchor, "b", 0, 90., BASE.plusMinutes(1));
        assertThat(incidents.list(plan.id(), "a", 20)).hasSize(2);
        assertThat(incidents.list(plan.id(), "b", 20)).singleElement()
                .satisfies(row -> assertThat(row.relatedEvidence()).isEmpty());

        Rule changedTrigger = tx.execute(s -> api.updateRule(plan.id(), grouped.ruleId(), rule(95), USER).getData());
        shellSample(changedTrigger, "a", 1, 40., BASE.plusMinutes(2));
        assertThat(incidents.detail(grouped.id()).status()).isEqualTo("FIRING");
        assertThat(incidents.list(plan.id(), "a", 20)).hasSize(2);

        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='a'");
        when(acl.isActiveGeneration(ACTOR, "a", 1)).thenReturn(false);
        when(acl.isActiveGeneration(ACTOR, "a", 2)).thenReturn(true);
        reconciler.reconcile(plan.id());
        Rule currentAnchor = api.rule(plan.id(), anchor.id(), USER).getData();
        shellSample(currentAnchor, "a", 0, 99., BASE.plusMinutes(3));
        assertThat(incidents.detail(grouped.id()).status()).isEqualTo("RETIRED");
        Incident newGeneration = incidents.list(plan.id(), "a", 20).get(0);
        assertThat(newGeneration.generation()).isEqualTo(2);
        assertThat(newGeneration.sessionId()).isNotEqualTo(grouped.sessionId());
        assertThat(newGeneration.previousSessionId()).isNull();
    }

    private void host(String id, long generation) {
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.1',1)", id, id);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,?,1)", id, generation);
    }

    private Plan managedPlan() {
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a", "b"));
        host("a", 1);
        host("b", 1);
        when(acl.isActiveGeneration(eq(ACTOR), anyString(), eq(1L))).thenReturn(true);
        when(monitor.createManaged(eq(ACTOR), any())).thenAnswer(call -> {
            MonitorProbeService.ProbeInput input = call.getArgument(1);
            return managedProbe(input, identities.activeGeneration(input.targetAgentId()).orElseThrow());
        });
        when(monitor.updateManaged(anyLong(), any())).thenAnswer(call -> {
            long probeId = call.getArgument(0);
            MonitorProbeService.ProbeInput input = call.getArgument(1);
            jdbc.update("UPDATE monitor_probe SET version=version+1,enabled=? WHERE id=?", input.enabled(), probeId);
            var probe = new MonitorProbe();
            probe.setId(probeId);
            probe.setTargetGeneration(1L);
            return probe;
        });
        return tx.execute(s -> api.create(plan("agent", List.of("a", "b"), List.of()), USER).getData());
    }

    private void shellSample(Rule rule, String host, long version, Double value, LocalDateTime at) {
        Instance instance = rule.instances().stream().filter(i -> i.agentId().equals(host)).findFirst().orElseThrow();
        tx.executeWithoutResult(s -> {
            long run = store.insert("""
                    INSERT INTO monitor_probe_run(probe_id,status,started_at,finished_at,probe_version,trusted)
                    VALUES(?,?,?,?,?,?)
                    """, instance.probeId(), value == null ? "UNKNOWN" : "HEALTHY", at.minusSeconds(1), at, version, value != null);
            if (value == null) return;
            jdbc.update("""
                    INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit,recorded_at)
                    VALUES(?,?,'value',?,'%',?)
                    """, instance.probeId(), run, value, at);
            String condition = store.json(Map.of("metric", "value", "comparator", rule.comparator(), "threshold", rule.threshold()));
            incidents.observe(new MonitorObservation(instance.probeId(), version, run, "SHELL", host, host,
                    instance.generation(), at, condition, Map.of("value", new Metric("value", value, "%"))));
        });
    }

    private long networkProbe(String kind, String target) {
        return store.insert("""
                INSERT INTO monitor_probe(name,kind,target,enabled,interval_seconds,timeout_seconds,created_by,
                        created_at,updated_at,version)
                VALUES('external',?,?,TRUE,60,10,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """, kind, target, ACTOR);
    }

    private MonitorProbe managedProbe(MonitorProbeService.ProbeInput input, long generation) {
        long id = store.insert("""
                INSERT INTO monitor_probe(name,kind,target,enabled,interval_seconds,timeout_seconds,created_by,
                        created_at,updated_at,version,managed,target_agent_id,target_generation)
                VALUES(?,'SHELL',?,?,60,10,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0,TRUE,?,?)
                """, input.name(), input.target(), input.enabled(), ACTOR, input.targetAgentId(), generation);
        var probe = new MonitorProbe();
        probe.setId(id);
        probe.setTargetGeneration(generation);
        return probe;
    }

    private MonitorObservation sample(long probe, long version, double value, LocalDateTime at) {
        return tx.execute(status -> {
            long run = store.insert("""
                    INSERT INTO monitor_probe_run(probe_id,status,started_at,finished_at,probe_version,trusted)
                    VALUES(?,?,?,?,?,TRUE)
                    """, probe, value >= 400 ? "UNHEALTHY" : "HEALTHY", at.minusSeconds(1), at, version);
            jdbc.update("""
                    INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit,recorded_at)
                    VALUES(?,?,'status_code',?,'code',?)
                    """, probe, run, value, at);
            var sample = new MonitorObservation(probe, version, run, "HTTP", "https://external.example/health",
                    "vantage", 99L, at, null, Map.of("status_code", new Metric("status_code", value, "code")));
            incidents.observe(sample);
            return sample;
        });
    }

    private void persistRun(String session, String run, String status, boolean finished) {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished)
                VALUES(?,?,?,1,0,'',FALSE,'[]',?)
                """, run, session, status, finished);
    }

    private List<String> names(String session, long actor, ChatExecutionMode mode) {
        var context = new AiToolContext(actor, "ai-ops", session, new AiToolContext.Global(), mode);
        return Arrays.stream(tools.callbacks(context).orElseThrow()).map(c -> c.getToolDefinition().name()).toList();
    }

    private static ClusterAgent member(String agent) {
        var member = new ClusterAgent();
        member.setClusterId(9L);
        member.setAgentId(agent);
        return member;
    }

    private static PlanInput plan(String type, List<String> ids, List<Long> probes) {
        return new PlanInput("Watch", "Investigate unavailability", type, ids, probes, true, false, List.of(),
                null, null, null);
    }

    private static RuleInput rule(double threshold) {
        return new RuleInput("root", "DISK_ROOT_PERCENT", "GT", threshold, 60, 10, true, "test rule", null);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(Class<T> type, T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(type.cast(value));
        return provider;
    }
}
