package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.action.BusinessDraft;
import com.easyshell.server.ai.action.BusinessDrafts;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiSessionWorkspaceService;
import com.easyshell.server.ai.service.ChatContinuationWaitingEvent;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.service.ChatTurnChangedEvent;
import com.easyshell.server.ai.service.ProviderConnectionRepository;
import com.easyshell.server.ai.service.WorkspaceTargetResolver;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ScopedOperationCallbacks;
import com.easyshell.server.ai.tool.scope.ScopedReadToolFactory;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.model.entity.ClusterAgent;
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
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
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
    private BusinessDrafts drafts;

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
        var cluster = new Cluster();
        cluster.setId(9L);
        when(clusters.findAllById(List.of(9L))).thenReturn(List.of(cluster));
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
        var chatSessions = new AiOpsChatSessions(sessions, mock(AiSessionWorkspaceService.class),
                mock(com.easyshell.server.ai.capability.SessionToolBindings.class));
        drafts = mock(BusinessDrafts.class);
        var approvals = mock(AiOpsCollectorApprovals.class);
        var plans = new AiOpsPlans(store, targets, clusters, acl, reconciler, chatSessions, drafts, approvals, nativeMonitors);
        var rules = new AiOpsRules(store, plans, targets, reconciler, access, monitorProvider,
                approvals, decisions);
        api = new AiOpsController(plans, incidents, rules, nativeMonitors);
        tools = new AiOpsSessionTools(access, store, rules, incidents, context, nativeMonitors, decisions);
        worker = new AiOpsSessionWorker(store, targets, context, chatSessions,
                new ChatRunRepository(jdbc), models, provider(AiChatService.class, chat), tx);
    }

    @Test
    void concurrentPlanDraftSubmissionsShareOneReceiptAndOneConfiguration() throws Exception {
        host("a", 3);
        host("b", 7);
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a", "b"));
        String key = "plan-card-1234567890";
        var input = new PlanInput(" Watch ", "Watch uptime", "agent", List.of("b", "a"), List.of(), true,
                false, List.of(), null, null, null, null, true, List.of("LOW"));
        when(drafts.get(ACTOR, key)).thenReturn(planDraft(key, 3, input));
        Callable<Plan> submit = () -> tx.execute(s -> api.create(input, USER, key, key, 3L).getData());
        var results = race(submit, submit);
        var accepted = results.get(0);
        assertThat(accepted.initializationSessionId()).isNotBlank();
        assertThat(results.get(1)).isEqualTo(accepted);
        assertThat(api.submitted(key, USER).getData()).isEqualTo(new PlanSubmission(accepted, new Monitoring(0, 0)));
        assertThat(api.plans(USER).getData()).containsExactly(accepted);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isOne();
        String digest = jdbc.queryForObject("SELECT request_digest FROM ai_ops_plan_submission WHERE plan_id=?",
                String.class, accepted.id());
        assertThat(digest).matches("[a-f0-9]{64}");
        verify(drafts).get(ACTOR, key);
        verify(drafts).accept(ACTOR, "OPS_PLAN", key, 3L, key, digest, accepted.id(), Map.of("a", 3L, "b", 7L));
        verify(drafts).recordPlan(eq(ACTOR), eq(key), eq(3L), eq(digest), eq(accepted.id()), eq(1L),
                any(PlanInput.class), eq(accepted.initializationSessionId()));

        // A missing response can be reconciled after the plan changes, without applying the old grant again.
        var disabled = tx.execute(s -> api.approvals(accepted.id(), new ApprovalSettings(accepted.version(),
                List.of(), accepted.approvalRevision()), USER).getData());
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of());
        var replay = submit.call();
        assertThat(replay.id()).isEqualTo(accepted.id());
        assertThat(replay.autoApproveLevels()).isEmpty();
        assertThat(replay.approvalRevision()).isEqualTo(disabled.approvalRevision());
        assertThat(replay.configuration()).isEqualTo(accepted.configuration());
        assertThatThrownBy(() -> tx.execute(s -> api.create(input, USER, key, key, 4L)))
                .hasMessage("AI_OPS_IDEMPOTENCY_CONFLICT");
        assertThatThrownBy(() -> tx.execute(s -> api.create(input, USER, key, null, null)))
                .hasMessage("AI_OPS_IDEMPOTENCY_CONFLICT");
        assertThatThrownBy(() -> tx.execute(s -> api.create(input.withApprovals(List.of("HIGH")), USER, key, key, 3L)))
                .hasMessage("AI_OPS_IDEMPOTENCY_CONFLICT");
        verifyNoMoreInteractions(drafts);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isOne();
    }

    @Test
    void planDraftRejectsManualSetupPartialHeadersAndReplacedHostsWithoutLeavingAClaim() {
        String key = "draft-plan-0123456789";
        var manual = new PlanInput("Manual", "Watch uptime", "agent", List.of("a"), List.of(),
                true, false, List.of(), null, null, null, null, false);
        var ai = new PlanInput("AI", manual.objective(), manual.targetType(), manual.targetIds(), List.of(),
                true, false, List.of(), null, null, null, null, true);
        assertThatThrownBy(() -> tx.execute(s -> api.create(manual, USER, key, key, 1L)))
                .hasMessage("AI_OPS_CHAT_AI_SETUP_REQUIRED");
        assertThatThrownBy(() -> tx.execute(s -> api.create(ai, USER, null, key, 1L))).hasMessage("AI_OPS_CHAT_DRAFT_INVALID");
        assertThatThrownBy(() -> tx.execute(s -> api.create(ai, USER, key, key, null))).hasMessage("AI_OPS_CHAT_DRAFT_INVALID");
        assertThatThrownBy(() -> tx.execute(s -> api.create(ai, USER, key, null, 1L))).hasMessage("AI_OPS_CHAT_DRAFT_INVALID");
        assertThatThrownBy(() -> tx.execute(s -> api.create(ai, USER, key, key + "x", 1L))).hasMessage("AI_OPS_CHAT_DRAFT_INVALID");
        assertThatThrownBy(() -> tx.execute(s -> api.create(ai, USER, " ", null, null))).hasMessage("AI_OPS_IDEMPOTENCY_KEY_INVALID");
        verifyNoInteractions(drafts);
        when(drafts.get(ACTOR, key)).thenReturn(planDraft(key, 1, ai));
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a"));
        assertThatThrownBy(() -> tx.execute(s -> api.create(ai, USER, key, key, 1L))).hasMessage("AI_OPS_HOST_UNAVAILABLE");
        host("a", 9);
        doAnswer(call -> {
            long id = call.getArgument(6);
            assertThat(store.plan(id, false).actorId()).isEqualTo(ACTOR);
            throw new BusinessException(409, "STALE_DRAFT");
        }).when(drafts).accept(eq(ACTOR), eq("OPS_PLAN"), eq(key), eq(1L), eq(key), anyString(), anyLong(), eq(Map.of("a", 9L)));
        assertThatThrownBy(() -> tx.execute(s -> api.create(ai, USER, key, key, 1L))).hasMessage("STALE_DRAFT");
        assertThatThrownBy(() -> api.submitted(key, USER)).hasMessage("AI_OPS_PLAN_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_plan_submission", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_plan", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isZero();
    }

    @Test
    void draftCannotSubstituteADynamicClusterWithTheSameHostOrChangeNetworkTargets() {
        host("a", 7);
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'a')");
        String key = "plan-scope-1234567890";
        var host = plan("agent", List.of("a"), List.of());
        var cluster = new PlanInput("Watch", host.objective(), "cluster", List.of("9"), List.of(),
                false, false, List.of(), null, null, null, null, true);
        assertThat(targets.generations(cluster, ACTOR)).isEqualTo(targets.generations(host, ACTOR));
        when(drafts.get(ACTOR, key)).thenReturn(planDraft(key, 1, host));
        assertThatThrownBy(() -> tx.execute(s -> api.create(cluster, USER, key, key, 1L))).hasMessage("CHAT_DRAFT_CHANGED");

        var network = new PlanInput("Watch", host.objective(), null, List.of(), List.of(),
                false, false, List.of(), null, null, null, List.of("https://example.test"), true);
        var changed = new PlanInput("Watch", host.objective(), null, List.of(), List.of(),
                false, false, List.of(), null, null, null, List.of("https://different.test"), true);
        when(drafts.get(ACTOR, key)).thenReturn(planDraft(key, 2, network));
        assertThatThrownBy(() -> tx.execute(s -> api.create(changed, USER, key, key, 2L))).hasMessage("CHAT_DRAFT_CHANGED");
        var accepted = tx.execute(s -> api.create(network, USER, key, key, 2L).getData());
        assertThat(accepted.configuration()).isNull();
        assertThat(api.plans(USER).getData()).containsExactly(accepted);
        verify(drafts).accept(eq(ACTOR), eq("OPS_PLAN"), eq(key), eq(2L), eq(key), anyString(), eq(accepted.id()), eq(Map.of()));
    }

    private static BusinessDraft planDraft(String id, long version, PlanInput input) {
        return new BusinessDraft(id, version, "OPS_PLAN", new BusinessDraft.DraftFields(input.name(),
                input.objective(), null, input.model(), input.provider(), input.reasoningEffort(), null,
                input.targetType(), input.targetIds(), input.enabled(), input.notifyCompleted(), input.notifyChannels(),
                input.networkTargets(), input.probeIds()), false, null);
    }

    @Test
    void vanishedModelRejectsPageCardAndEditButNotAnAcceptedReceipt() {
        var catalog = new ProviderConnectionRepository(jdbc);
        catalog.insertConnection("conn_ops", "Ops", null, "OLLAMA", "NONE", "http://localhost:11434", null, ACTOR);
        long model = catalog.addModel("conn_ops", "chat-v2", "Chat", "PROVIDER", true, null, null, null, null);
        var input = modelPlan("conn_ops", "chat-v2");
        String key = "model-page-12345678";
        String card = "model-card-12345678";
        var accepted = tx.execute(s -> api.create(input, USER, key, null, null).getData());
        assertThat(accepted.model()).isEqualTo(input.model());
        assertThat(accepted.provider()).isEqualTo(input.provider());
        assertThat(accepted.reasoningEffort()).isEqualTo("high");
        assertThat(jdbc.update("UPDATE ai_provider_model SET missing=TRUE WHERE id=?", model)).isOne();
        var replay = tx.execute(s -> api.create(input, USER, key, null, null).getData());
        assertThat(replay).isEqualTo(accepted);
        assertModelUnavailable(() -> api.create(input, USER, null, null, null));
        assertModelUnavailable(() -> api.create(input, USER, card, card, 1L));
        assertModelUnavailable(() -> api.update(accepted.id(), input.withApprovals(List.of("HIGH")), USER,
                accepted.version(), accepted.approvalRevision()));
        assertThat(api.plan(accepted.id(), USER).getData()).isEqualTo(accepted);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_plan_submission", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isOne();
        verifyNoInteractions(drafts);

        jdbc.update("UPDATE ai_provider_model SET missing=FALSE WHERE id=?", model);
        when(drafts.get(ACTOR, card)).thenReturn(planDraft(card, 1, input));
        var confirmed = tx.execute(s -> api.create(input, USER, card, card, 1L).getData());
        verify(drafts).accept(eq(ACTOR), eq("OPS_PLAN"), eq(card), eq(1L), eq(card), anyString(),
                eq(confirmed.id()), eq(Map.of()));
        assertThat(confirmed.model()).isEqualTo("chat-v2");
        jdbc.update("DELETE FROM ai_provider_model WHERE id=?", model);
        assertModelUnavailable(() -> api.update(confirmed.id(), input, USER, confirmed.version(), null));
        var cleared = tx.execute(s -> api.update(confirmed.id(), modelPlan(null, null), USER, confirmed.version(), null).getData());
        assertThat(cleared.model()).isNull();
        assertThat(cleared.provider()).isNull();
        verifyNoInteractions(models, chat);
    }

    @Test
    void explicitPlanSelectionMustBeAnAvailableChatPairWithoutGuessingDefaults() {
        var catalog = new ProviderConnectionRepository(jdbc);
        catalog.insertConnection("conn_ops", "Ops", null, "OLLAMA", "NONE", "http://localhost:11434", null, ACTOR);
        catalog.addModel("conn_ops", "chat", "Chat", "MANUAL", true, null, null, null, null);
        catalog.addModel("conn_ops", "bge-small", null, "MANUAL", true, null, null, null, "{\"chat\":false}");
        catalog.addModel("conn_ops", "other", null, "PROVIDER", true, "{\"chat\":false}", null, null, null);
        catalog.addModel("conn_ops", "off", null, "MANUAL", false, null, null, null, null);
        for (var input : List.of(modelPlan("conn_ops", null), modelPlan(null, "chat"), modelPlan("default", "chat"),
                modelPlan("bad", "chat"), modelPlan("conn_ops", "Chat"), modelPlan("conn_ops", "bge-small"),
                modelPlan("conn_ops", "other"), modelPlan("conn_ops", "off"), modelPlan("conn_gone", "chat"))) {
            assertModelUnavailable(() -> api.create(input, USER, null, null, null));
        }
        var selection = modelPlan("conn_ops", "chat");
        jdbc.update("INSERT INTO system_config(config_key,config_value,config_group) VALUES ('ai.enabled','false','ai')");
        assertModelUnavailable(() -> api.create(selection, USER, null, null, null));
        jdbc.update("UPDATE system_config SET config_value='true' WHERE config_key='ai.enabled'");
        jdbc.update("UPDATE ai_provider_connection SET auth_type='API_KEY' WHERE id='conn_ops'");
        assertModelUnavailable(() -> api.create(selection, USER, null, null, null));
        jdbc.update("UPDATE ai_provider_connection SET auth_type='NONE' WHERE id='conn_ops'");
        jdbc.update("UPDATE ai_provider_connection SET enabled=FALSE WHERE id='conn_ops'");
        assertModelUnavailable(() -> api.create(selection, USER, null, null, null));
        jdbc.update("UPDATE ai_provider_connection SET enabled=TRUE,archived_at=CURRENT_TIMESTAMP WHERE id='conn_ops'");
        assertModelUnavailable(() -> api.create(selection, USER, null, null, null));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_plan", Integer.class)).isZero();

        jdbc.update("""
                INSERT INTO system_config(config_key,config_value,config_group)
                VALUES ('ai.ollama.base-url','http://localhost:11434','ai'),('ai.ollama.model','local-chat','ai')
                """);
        assertModelUnavailable(() -> api.create(modelPlan("ollama", "unknown"), USER, null, null, null));
        assertThat(create(modelPlan("ollama", "local-chat")).model()).isEqualTo("local-chat");
        assertThat(create(modelPlan("default", null)).configuration().status()).isEqualTo("PENDING");
        verifyNoInteractions(models, chat);
    }

    private static PlanInput modelPlan(String provider, String model) {
        return new PlanInput("Monitor", "Check uptime", null, List.of(), List.of(), true,
                false, List.of(), provider, model, null, List.of("https://example.test"), true, null, "high");
    }

    private void assertModelUnavailable(Runnable command) {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> command.run()))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400))
                .hasMessage("AI_OPS_MODEL_UNAVAILABLE");
    }

    @Test
    void planEditorAndApprovalPanelShareOneRevisionWithoutReconfiguringThePlan() throws Exception {
        var input = new PlanInput("Monitor", "Watch uptime", null, List.of(), List.of(), true,
                false, List.of(), null, null, null, List.of("https://example.test"), true, List.of("LOW"));
        var plan = create(input);
        long id = plan.id();
        var disable = new ApprovalSettings(plan.version(), List.of(), plan.approvalRevision());
        var edit = input.withApprovals(List.of("MEDIUM"));
        var results = race(
                () -> catchThrowable(() -> tx.execute(s -> api.approvals(id, disable, USER))),
                () -> catchThrowable(() -> tx.execute(s -> api.update(id, edit, USER, plan.version(), plan.approvalRevision()))));
        assertThat(results).filteredOn(java.util.Objects::nonNull).singleElement().satisfies(error ->
                assertThat(error).isInstanceOf(BusinessException.class).hasMessage("AI_OPS_PLAN_CHANGED"));
        var current = api.plan(id, USER).getData();
        assertThat(current.autoApproveLevels()).isEqualTo(results.get(0) == null ? disable.levels() : edit.autoApproveLevels());
        assertThat(current.approvalRevision()).isEqualTo(plan.approvalRevision() + 1);
        assertThat(current.version()).isEqualTo(plan.version());
        assertThat(current.initializationSessionId()).isEqualTo(plan.initializationSessionId());
        assertThat(api.configuration(plan.initializationSessionId(), USER).getData().approvals())
                .isEqualTo(new ApprovalSettings(plan.version(), current.autoApproveLevels(), current.approvalRevision()));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT definition_json FROM ai_ops_plan WHERE id=?", String.class, id))
                .doesNotContain("approvalRevision");
    }

    @Test
    void scriptConsentIsExplicitAndLegacyUpdatesMayOnlyNarrowIt() {
        var plan = managedPlan();
        var both = List.of("LOW", "MEDIUM");
        var invalid = new ApprovalSettings(plan.version(), both, plan.approvalRevision(), List.of("HIGH"));
        assertThatThrownBy(() -> tx.execute(s -> api.approvals(plan.id(), invalid, USER)))
                .isInstanceOf(BusinessException.class).hasMessage("AI_OPS_APPROVAL_LEVELS_INVALID");
        var grant = new ApprovalSettings(plan.version(), both, plan.approvalRevision(), List.of("MEDIUM"));
        var saved = tx.execute(s -> api.approvals(plan.id(), grant, USER).getData());
        var partial = plan("agent", plan.targetIds(), List.of()).withApprovals(null, List.of());
        assertThatThrownBy(() -> tx.execute(s -> api.update(plan.id(), partial, USER, plan.version(), saved.approvalRevision())))
                .isInstanceOf(BusinessException.class).hasMessage("AI_OPS_APPROVAL_LEVELS_INVALID");
        var legacy = new ApprovalSettings(plan.version(), List.of("MEDIUM", "HIGH"), saved.approvalRevision(), null);
        var kept = tx.execute(s -> api.approvals(plan.id(), legacy, USER).getData());
        assertThat(kept.incidentScriptLevels()).containsExactly("MEDIUM");
        var revoke = new ApprovalSettings(plan.version(), List.of("HIGH"), kept.approvalRevision(), null);
        tx.executeWithoutResult(s -> api.approvals(plan.id(), revoke, USER));
        assertThat(api.plan(plan.id(), USER).getData().incidentScriptLevels()).isEmpty();
    }

    @Test
    void scopeChangeCannotInheritAnUnseenConcurrentGrant() {
        var plan = managedPlan();
        var grant = new ApprovalSettings(plan.version(), List.of("HIGH"), plan.approvalRevision());
        var current = tx.execute(s -> api.approvals(plan.id(), grant, USER).getData());
        var change = plan("agent", List.of("b"), List.of());
        assertPlanChanged(() -> api.update(plan.id(), change, USER, plan.version(), plan.approvalRevision()));
        assertPlanChanged(() -> api.update(plan.id(), change, USER, plan.version(), null));
        assertThat(api.plan(plan.id(), USER).getData().targetIds()).isEqualTo(plan.targetIds());
        var saved = tx.execute(s -> api.update(plan.id(), change, USER, plan.version(), current.approvalRevision()).getData());
        assertThat(saved.targetIds()).containsExactly("b");
        assertThat(saved.approvalRevision()).isEqualTo(current.approvalRevision());
        assertThat(saved.incidentScriptLevels()).containsExactly("HIGH");
    }

    @Test
    void fullEditsAndManualRunCheckBusinessVersionSeparatelyFromApprovalsAndWake() {
        var plan = managedPlan();
        long id = plan.id();
        var old = plan("agent", plan.targetIds(), List.of());
        var pause = new PlanInput(plan.name(), plan.objective(), "agent", List.of("b"), List.of(),
                false, false, List.of(), null, null, null);
        assertPlanChanged(() -> api.update(id, pause, USER, null, null));
        assertPlanChanged(() -> api.update(id, old.withApprovals(List.of("HIGH")), USER, null, plan.approvalRevision()));
        assertPlanChanged(() -> api.update(id, old.withApprovals(List.of("HIGH")), USER, plan.version(), null));
        var paused = tx.execute(s -> api.update(id, pause, USER, plan.version(), null).getData());
        assertThat(paused.version()).isEqualTo(plan.version() + 1);
        assertThat(paused.approvalRevision()).isEqualTo(plan.approvalRevision());
        assertPlanChanged(() -> api.update(id, old, USER, plan.version(), null));
        assertPlanChanged(() -> api.update(id, old.withApprovals(List.of("HIGH")), USER, plan.version(), paused.approvalRevision()));
        assertPlanChanged(() -> api.run(id, USER, plan.version()));
        assertThat(api.plan(id, USER).getData()).isEqualTo(paused);
        assertThat(paused.enabled()).isFalse();
        assertThat(paused.targetIds()).containsExactly("b");
        assertThat(paused.configuration().status()).isEqualTo("CANCELLED");
        assertThatThrownBy(() -> tx.execute(s -> api.run(id, USER, paused.version()))).hasMessage("AI_OPS_PLAN_DISABLED");

        var commands = new MonitorTriggerCommands(store, targets);
        tx.executeWithoutResult(s -> commands.wake(ACTOR, id, paused.wakeVersion(), false));
        var resumed = tx.execute(s -> api.update(id, plan("agent", List.of("b"), List.of()), USER,
                paused.version(), null).getData());
        assertThat(resumed.wakeEnabled()).isFalse();
        assertThat(resumed.wakeVersion()).isEqualTo(paused.wakeVersion() + 1);
        assertPlanChanged(() -> api.run(id, USER, paused.version()));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isOne();
        var explicit = tx.execute(s -> api.run(id, USER, resumed.version()).getData());
        assertThat(explicit.sessionId()).isNotEqualTo(plan.initializationSessionId());
        assertPlanChanged(() -> api.run(id, USER, plan.version()));
        assertThat(tx.execute(s -> api.run(id, USER, null).getData()).sessionId()).isEqualTo(explicit.sessionId());
    }

    private void assertPlanChanged(Runnable command) {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> command.run()))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409))
                .hasMessage("AI_OPS_PLAN_CHANGED");
    }

    @Test
    void racingFullEditsOnlyApplyTheWinnerEvenWhenBothOmitApprovalLevels() throws Exception {
        var plan = managedPlan();
        long id = plan.id();
        var pause = new PlanInput(plan.name(), plan.objective(), "agent", List.of("a"), List.of(),
                false, false, List.of(), null, null, null);
        var changeTarget = plan("agent", List.of("b"), List.of());
        var results = race(
                () -> catchThrowable(() -> tx.execute(s -> api.update(id, pause, USER, plan.version(), null))),
                () -> catchThrowable(() -> tx.execute(s -> api.update(id, changeTarget, USER, plan.version(), null))));
        assertThat(results).filteredOn(java.util.Objects::nonNull).singleElement().satisfies(error ->
                assertThat(error).isInstanceOf(BusinessException.class).hasMessage("AI_OPS_PLAN_CHANGED"));
        var winner = results.get(0) == null ? pause : changeTarget;
        var current = api.plan(id, USER).getData();
        assertThat(current.version()).isEqualTo(plan.version() + 1);
        assertThat(current.approvalRevision()).isEqualTo(plan.approvalRevision());
        assertThat(current.enabled()).isEqualTo(winner.enabled());
        assertThat(current.targetIds()).isEqualTo(winner.targetIds());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start WHERE status='PENDING'", Integer.class))
                .isEqualTo(winner.enabled() ? 1 : 0);
    }

    private static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var futures = List.of(first, second).stream().map(task -> workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return task.call();
            })).toList();
            return Arrays.asList(futures.get(0).get(10, TimeUnit.SECONDS), futures.get(1).get(10, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void atomicNetworkEdgeTracksTrendAndRecoveryWithoutInferringAnExecutionTarget() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        Plan plan = create(plan(null, List.of(), List.of(probe)));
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
        assertThat(store.incident(initial.id()).orElseThrow().latest().value()).isEqualTo(503);
        assertThat(incidents.detail(initial.id()).latest().value()).isEqualTo(508);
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
    void batchSwitchSuspendsManagedHostsAndRestoresOnlyCurrentInstancesWithoutChangingWakeConsent() {
        var plan = managedPlan();
        var commands = new MonitorTriggerCommands(store, targets);
        tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), plan.wakeVersion(), false));
        Rule rule = tx.execute(s -> api.createRule(plan.id(), rule(70), USER).getData());
        assertThat(rule.instances()).hasSize(2);
        var current = api.plan(plan.id(), USER).getData();
        var paused = tx.execute(s -> api.setEnabled(new PlanSwitch(false, List.of(revision(current))), USER).getData().get(0));
        for (var instance : rule.instances()) verify(monitor).suspendManaged(instance.probeId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_rule_instance WHERE status='ACTIVE'", Integer.class)).isZero();
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='b'");
        var resumed = tx.execute(s -> api.setEnabled(new PlanSwitch(true, List.of(revision(paused))), USER).getData().get(0));
        assertThat(resumed.wakeEnabled()).isFalse();
        assertThat(resumed.wakeVersion()).isEqualTo(current.wakeVersion());
        var instances = api.rule(plan.id(), rule.id(), USER).getData().instances();
        assertThat(instances).extracting(Instance::agentId).containsExactly("a", "b");
        assertThat(instances.get(0).probeId()).isEqualTo(rule.instances().get(0).probeId());
        assertThat(instances.get(1).probeId()).isNotEqualTo(rule.instances().get(1).probeId());
        verify(monitor).retireManaged(rule.instances().get(1).probeId());
    }

    @Test
    void switchingPlansChecksTheWholeSelectionAndPreservesSharedMonitoringAndConsent() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        var input = new PlanInput("Manual plan", "Investigate 5xx", null, List.of(), List.of(probe),
                true, false, List.of(), null, null, null, null, false);
        var a = create(input);
        var b = create(input);
        var first = revision(a);
        var second = revision(b);
        var stale = new PlanRevision(b.id(), b.version(), b.wakeVersion() + 1, b.approvalRevision());
        assertPlanChanged(() -> tx.execute(s -> api.setEnabled(new PlanSwitch(false, List.of(first, stale)), USER)));
        assertThat(api.plan(a.id(), USER).getData().enabled()).isTrue();
        var pause = new PlanSwitch(false, List.of(second, first));
        var paused = tx.execute(s -> api.setEnabled(pause, USER).getData());
        assertThat(paused).extracting(Plan::enabled).containsExactly(false, false);
        assertPlanChanged(() -> tx.execute(s -> api.setEnabled(pause, USER)));
        assertThat(jdbc.queryForObject("SELECT enabled FROM monitor_probe WHERE id=?", Boolean.class, probe)).isTrue();
        var resume = new PlanSwitch(true, paused.stream().map(AiOpsPipelineTest::revision).toList());
        var resumed = tx.execute(s -> api.setEnabled(resume, USER).getData());
        assertThat(resumed).allSatisfy(row -> {
            assertThat(row.enabled()).isTrue();
            assertThat(row.configuration()).isNull();
            assertThat(row.approvalRevision()).isEqualTo(a.approvalRevision());
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action IN ('PLAN_ENABLE','PLAN_PAUSE')",
                Integer.class)).isEqualTo(4);
    }

    private static PlanRevision revision(Plan plan) {
        return new PlanRevision(plan.id(), plan.version(), plan.wakeVersion(), plan.approvalRevision());
    }

    @Test
    void manualPlanDoesNotStartConfigurationOnSaveOrEnableButStillInvestigatesItsLinkedMonitor() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        var input = new PlanInput("Manual plan", "Investigate 5xx", null, List.of(), List.of(probe),
                true, false, List.of(), null, null, null, null, false);
        Plan plan = create(input);
        assertThat(plan.autoConfigure()).isFalse();
        assertThat(plan.configuration()).isNull();

        var paused = new PlanInput(plan.name(), plan.objective(), null, List.of(), List.of(probe),
                false, false, List.of(), null, null, null);
        var disabled = tx.execute(status -> api.update(plan.id(), paused, USER, plan.version(), null).getData());
        var resumed = new PlanInput(plan.name(), plan.objective(), null, List.of(), List.of(probe),
                true, false, List.of(), null, null, null, List.of("https://external.example/health"));
        Plan updated = tx.execute(status -> api.update(plan.id(), resumed, USER, disabled.version(), null).getData());
        assertThat(updated.autoConfigure()).isFalse();
        assertThat(updated.configuration()).isNull();
        assertThat(store.latestConfiguration(plan.id())).isEmpty();

        sample(probe, 0, 503, BASE);
        assertThat(incidents.list(plan.id(), null, 10)).singleElement()
                .satisfies(incident -> assertThat(incident.sessionId()).startsWith("ops_incident_"));

        Start requested = tx.execute(status -> api.run(plan.id(), USER, updated.version()).getData());
        assertThat(requested.sessionId()).startsWith("ops_config_");
        assertThat(api.plan(plan.id(), USER).getData().autoConfigure()).isFalse();
    }

    @Test
    void aContextWithoutFrozenLinksCannotAdoptTheCurrentConfiguration() {
        var actor = admittedConfiguration();
        var unbound = actor.withLinks(ChatSessionLinks.NONE);
        assertThat(tools.operationsCallbacks(unbound)).isEmpty();
        assertThat(tools.catalog(unbound)).isEmpty();
        assertThatThrownBy(() -> tools.new ConfigRead(unbound).describeOpsPlan())
                .hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }

    @Test void legacyProbeCatalogDoesNotInventHostOrNetworkWriteTargets() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        var session = create(plan(null, List.of(), List.of(probe))).initializationSessionId();
        OpsChatAdmission.bind(jdbc, session, "setup");
        var context = linkedContext(session);
        for (var mode : ChatExecutionMode.values()) {
            assertThat(tools.catalog(context.withExecutionMode(mode))).extracting(c -> c.getToolDefinition().name())
                    .containsExactlyInAnyOrder("describeOpsPlan", "readOpsNetworkProbe");
        }
    }

    @Test
    void aRetainedConfigurationCallbackRejectsAReassignedFirstAttempt() {
        var reader = tools.new ConfigRead(admittedConfiguration());
        assertThat(jdbc.update("UPDATE ai_chat_run_attempt SET attempt_no=2 WHERE run_id='setup'")).isOne();
        assertThatThrownBy(reader::describeOpsPlan).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }

    @Test
    void aRetainedConfigurationCallbackCannotReadAnArchivedSession() {
        var actor = admittedConfiguration();
        var reader = tools.new ConfigRead(actor);
        assertThat(jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id=?", actor.sessionId()))
                .isOne();
        assertThatThrownBy(reader::describeOpsPlan).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }

    private AiToolContext admittedConfiguration() {
        var plan = managedPlan();
        var session = plan.initializationSessionId();
        OpsChatAdmission.bind(jdbc, session, "setup");
        var actor = linkedContext(session);
        assertThat(tools.new ConfigRead(actor).describeOpsPlan().planId()).isEqualTo(plan.id());
        return actor;
    }

    private AiToolContext linkedContext(String session) {
        return new AiToolContext(ACTOR, null, session, new AiToolContext.Global())
                .withLinks(ChatSessionLinks.read(jdbc, session));
    }

    @Test
    void retainedAutomaticCallbacksCannotReadWriteOrTrialAcrossAPauseAndResume() {
        host("a", 1);
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a"));
        when(acl.isActiveGeneration(ACTOR, "a", 1)).thenReturn(true);
        var plan = create(new PlanInput("Automatic", "Watch disk and latency", "agent",
                List.of("a"), List.of(), true, false, List.of(), null, null, null,
                List.of("https://external.example/health")));
        String session = plan.initializationSessionId();
        OpsChatAdmission.bind(jdbc, session, "setup");
        var actor = linkedContext(session);
        var retained = Arrays.stream(tools.operationsCallbacks(actor))
                .collect(Collectors.toMap(c -> c.getToolDefinition().name(), c -> c));
        var preview = Arrays.stream(tools.catalog(actor.withExecutionMode(ChatExecutionMode.PLAN)))
                .collect(Collectors.toMap(c -> c.getToolDefinition().name(), c -> c));
        assertThat(preview.keySet()).containsExactlyInAnyOrderElementsOf(Arrays.stream(tools.catalog(actor))
                .map(c -> c.getToolDefinition().name()).toList());
        assertThat(preview.keySet()).contains("describeOpsPlan", "listOpsRules", "listOpsNetworkMonitors", "findOpsMonitorSources")
                .doesNotContain("readOpsNetworkProbe", "executeScript");
        for (String id : List.of("tryOpsRule", "tryOpsNetworkMonitor", "subscribeOpsMonitorSource")) {
            assertThat(preview.get(id).call("{}")).contains("MODE_REQUIRED", "\"executed\":false");
        }
        assertThat(retained.get("describeOpsPlan").call("{}")).contains("Watch disk and latency");
        assertThat(tx.execute(s -> api.run(plan.id(), USER, null).getData()).sessionId()).isEqualTo(session);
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
        var manual = tx.execute(s -> api.run(plan.id(), USER, null).getData());
        assertThat(manual.sessionId()).isNotEqualTo(session);
        OpsChatAdmission.bind(jdbc, manual.sessionId(), "explicit");
        tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), 3, false));
        assertThat(tx.execute(s -> api.run(plan.id(), USER, null).getData()).sessionId()).isEqualTo(manual.sessionId());
        var explicit = linkedContext(manual.sessionId());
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

        var explicit = tx.execute(s -> api.run(plan.id(), USER, plan.version()).getData());
        assertThat(explicit.sessionId()).isNotEqualTo(session);
        jdbc.update("UPDATE ai_ops_start SET status='WAITING',run_id='explicit' WHERE session_id=?", explicit.sessionId());
        tx.executeWithoutResult(s -> commands.wake(ACTOR, plan.id(), 3, false));
        var waiting = new Start(explicit.sessionId(), "explicit", "WAITING", null);
        assertThat(api.plans(USER).getData()).extracting(Plan::configuration).containsExactly(waiting);
        assertThat(api.plan(plan.id(), USER).getData().configuration()).isEqualTo(waiting);
        assertThat(tx.execute(s -> api.run(plan.id(), USER, null).getData()).sessionId()).isEqualTo(explicit.sessionId());
        assertThat(api.configuration(session, USER).getData().configuration()).isEqualTo(historical);
    }

    @Test
    void aWaitingCollectorCannotRegainAutomaticApprovalAfterResumeButAnExplicitSessionCanStillApprove() {
        var plan = managedPlan();
        tx.executeWithoutResult(s -> api.approvals(plan.id(),
                new ApprovalSettings(plan.version(), List.of("LOW"), plan.approvalRevision()), USER));
        var commands = new MonitorTriggerCommands(store, targets);
        var confirmations = mock(DispatchConfirmationService.class);
        var approvals = new AiOpsAutoApproval(store, provider(DispatchConfirmationService.class, confirmations));
        String session = plan.initializationSessionId();
        var request = new OpsApprovalWait(store, session).collector("automatic", 1);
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
        var manual = tx.execute(s -> api.run(plan.id(), USER, null).getData());
        assertThat(manual.sessionId()).isNotEqualTo(session);
        var personal = new OpsApprovalWait(store, manual.sessionId()).collector("explicit", 2);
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

    @Test
    void configurationApprovalFollowsTheLatestAttemptOfTheOriginalTurnOnly() {
        var plan = managedPlan();
        tx.executeWithoutResult(s -> api.approvals(plan.id(),
                new ApprovalSettings(plan.version(), List.of("LOW"), plan.approvalRevision()), USER));
        var confirmations = mock(DispatchConfirmationService.class);
        var approvals = new AiOpsAutoApproval(store, provider(DispatchConfirmationService.class, confirmations));
        String session = plan.initializationSessionId();
        var source = DispatchSource.chatSession(session, null);
        var waits = new OpsApprovalWait(store, session);
        var first = waits.collector("first", 1);
        var second = waits.collector("second", 2);
        assertThat(store.start(session).orElseThrow().runId()).isEqualTo("run-first");
        assertThat(api.configuration(session, USER).getData().configuration().runId()).isEqualTo("run-second");
        assertThat(api.plans(USER).getData().get(0).configuration().runId()).isEqualTo("run-second");
        tx.executeWithoutResult(s -> {
            assertThat(approvals.allows(first, source)).isFalse();
            assertThat(approvals.allows(second, source)).isTrue();
        });

        // The synchronous waiting event precedes the stream finalizer and the turn projection.
        tx.executeWithoutResult(s -> {
            s.setRollbackOnly();
            jdbc.update("UPDATE ai_ops_start SET status='RUNNING'");
            jdbc.update("UPDATE ai_chat_turn SET status='RUNNING',approval_task_id=NULL");
            jdbc.update("UPDATE ai_chat_run_attempt SET status='RUNNING' WHERE run_id='run-second'");
            jdbc.update("UPDATE ai_chat_run_snapshot SET status='RUNNING',finished=FALSE WHERE run_id='run-second'");
            assertThat(approvals.allows(second, source)).isTrue();
            jdbc.update("UPDATE ai_chat_run_snapshot SET status='WAITING_INPUT',finished=TRUE WHERE run_id='run-second'");
            assertThat(approvals.allows(second, source)).isTrue();
        });
        for (String change : List.of(
                "UPDATE ai_ops_start SET run_id='run-second'",
                "UPDATE ai_chat_run_attempt SET turn_id='another-turn' WHERE run_id='run-first'",
                "UPDATE ai_chat_run_attempt SET status='FAILED' WHERE run_id='run-first'",
                "UPDATE ai_chat_turn SET active_run_id='run-first'",
                "UPDATE ai_chat_turn SET approval_task_id='first'",
                "UPDATE ai_chat_turn SET status='CANCELLED',finished_at=CURRENT_TIMESTAMP(6)",
                "UPDATE ai_chat_run_attempt SET session_id='foreign' WHERE run_id='run-second'",
                "UPDATE ai_chat_run_snapshot SET status='INTERRUPTED' WHERE run_id='run-second'",
                "UPDATE ai_chat_session SET user_id=99",
                "UPDATE ai_chat_shell_invocation SET origin_run_id='run-first' WHERE approval_task_id='second'",
                "UPDATE ai_chat_continuation SET suspended_run_id='run-first' WHERE wait_ref='second'",
                "UPDATE ai_chat_continuation SET answer_json='{}' WHERE wait_ref='second'",
                "UPDATE ai_chat_continuation SET successor_run_id='next' WHERE wait_ref='second'",
                "UPDATE ai_chat_continuation SET state='READY' WHERE wait_ref='first'",
                "INSERT INTO ai_chat_turn(id,session_id,user_id,status) SELECT 'other',session_id,user_id,'RUNNING' FROM ai_chat_turn")) {
            tx.executeWithoutResult(s -> {
                s.setRollbackOnly();
                assertThat(jdbc.update(change)).as(change).isOne();
                assertThat(approvals.allows(second, source)).as(change).isFalse();
            });
        }
        tx.executeWithoutResult(s -> {
            s.setRollbackOnly();
            persistRun(session, "newer", "COMPLETED", true);
            assertThat(approvals.allows(second, source)).isFalse();
        });
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('newer',?,?,3,'RUNNING')
                """, session, session);
        tx.executeWithoutResult(s -> assertThat(approvals.allows(second, source)).isFalse());
        approvals.waiting(new ChatContinuationWaitingEvent(session, ACTOR, "RISK_CONFIRMATION", "second"));
        approvals.reconcile();
        verifyNoInteractions(confirmations);
    }

    @Test
    void resumedIncidentRepairRequiresTheFiringStartCurrentWakeAndExactInvocation() {
        var plan = managedPlan();
        tx.executeWithoutResult(s -> api.approvals(plan.id(),
                new ApprovalSettings(plan.version(), List.of("LOW"), plan.approvalRevision()), USER));
        var rule = tx.execute(s -> api.createRule(plan.id(), rule(70), USER).getData());
        shellSample(rule, "a", 0, 80., BASE);
        var incident = incidents.list(plan.id(), "a", 10).get(0);
        var source = DispatchSource.chatSession(incident.sessionId(), null);
        var waits = new OpsApprovalWait(store, incident.sessionId());
        waits.collector("collect", 2);
        var repair = waits.repair("repair");
        var confirmations = mock(DispatchConfirmationService.class);
        var approvals = new AiOpsAutoApproval(store, provider(DispatchConfirmationService.class, confirmations));
        assertThat(store.start(incident.sessionId()).orElseThrow().runId()).isEqualTo("run-collect");
        assertThat(incidents.detail(incident.id()).start().runId()).isEqualTo("run-repair");
        var competing = new TransactionTemplate(tx.getTransactionManager());
        competing.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(s -> {
            assertThat(approvals.allows(repair, source)).isTrue();
            // Until the decision commits, a competing writer cannot revoke or replace any of these facts.
            competing.executeWithoutResult(other -> {
                for (String rows : List.of("ai_ops_plan", "ai_ops_start WHERE incident_id IS NOT NULL",
                        "ai_ops_incident", "ai_ops_repair_attempt", "ai_chat_continuation WHERE wait_ref='repair'",
                        "ai_chat_turn WHERE approval_task_id='repair'", "ai_chat_run_attempt WHERE run_id='run-repair'",
                        "ai_chat_run_snapshot WHERE run_id='run-repair'", "ai_chat_shell_invocation WHERE approval_task_id='repair'")) {
                    assertThat(jdbc.queryForList("SELECT 1 FROM " + rows + " FOR UPDATE SKIP LOCKED", Integer.class))
                            .as(rows).isEmpty();
                }
            });
        });
        approvals.reconcile();
        verify(confirmations).confirmForOpsPlan("repair", ACTOR);
        for (String change : List.of(
                "UPDATE ai_ops_start SET run_id='foreign' WHERE incident_id IS NOT NULL",
                "UPDATE ai_ops_plan SET version=version+1",
                "UPDATE ai_ops_plan SET wake_version=wake_version+1",
                "UPDATE ai_ops_plan SET wake_enabled=FALSE",
                "UPDATE ai_ops_incident SET status='RECOVERED'",
                "UPDATE ai_ops_repair_attempt SET invocation_id='inv-collect'")) {
            tx.executeWithoutResult(s -> {
                s.setRollbackOnly();
                assertThat(jdbc.update(change)).as(change).isOne();
                assertThat(approvals.allows(repair, source)).as(change).isFalse();
            });
        }
    }

    @Test
    void sweepClosesBoundConfigurationAndIncidentOnlyAfterTheirExactRunsFinishWithoutTurns() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        var plan = create(plan(null, List.of(), List.of(probe)));
        sample(probe, 0, 503, BASE);
        var incident = incidents.list(plan.id(), null, 10).get(0);
        doAnswer(call -> {
            AiChatRequest request = call.getArgument(0);
            String session = request.getSessionId();
            String run = session.equals(incident.sessionId()) ? "incident" : "config";
            persistRun(session, run, "RUNNING", false);
            BiConsumer<String, String> bind = call.getArgument(3);
            bind.accept(run, session);
            throw new IllegalStateException("Registration failed after binding");
        }).when(chat).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());
        worker.sweep();
        persistRun(plan.initializationSessionId(), "unrelated", "FAILED", true);
        worker.sweep();
        assertThat(api.plan(plan.id(), USER).getData().configuration().status()).isEqualTo("RUNNING");
        assertThat(incidents.detail(incident.id()).start().status()).isEqualTo("RUNNING");

        jdbc.update("UPDATE ai_chat_run_snapshot SET status='INTERRUPTED',finished=TRUE WHERE run_id='config'");
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='FAILED',finished=TRUE WHERE run_id='incident'");
        var ended = new HashMap<String, Start>();
        for (String status : List.of("COMPLETED", "CANCELLED")) {
            var session = create(modelPlan(null, null)).initializationSessionId();
            String run = "bound-" + status;
            jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id=? WHERE session_id=?", run, session);
            persistRun(session, run, status, true);
            ended.put(session, new Start(session, run, status, null));
        }
        worker.sweep();
        worker.sweep();
        assertThat(api.plan(plan.id(), USER).getData().configuration())
                .isEqualTo(new Start(plan.initializationSessionId(), "config", "INTERRUPTED", "AI_OPS_CHAT_RUN_INTERRUPTED"));
        assertThat(incidents.detail(incident.id()).start())
                .isEqualTo(new Start(incident.sessionId(), "incident", "FAILED", "AI_OPS_CHAT_RUN_FAILED"));
        ended.forEach((session, start) -> assertThat(store.start(session).orElseThrow().view()).isEqualTo(start));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isEqualTo(4);
        verify(chat, times(2)).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());
    }

    @Test
    void creationReceiptDoesNotFollowALaterManualConfigurationOfTheSameVersion() {
        var key = "receipt-configuration-2026";
        var input = plan(null, List.of(), List.of(networkProbe("HTTP", "https://external.example/health")));
        var created = tx.execute(s -> api.create(input, USER, key, null, null).getData());
        var first = created.initializationSessionId();
        assertThat(first).isNotBlank();
        var original = new OpsStartOrigin(OpsStartOrigin.Kind.AUTO_CONFIGURE, ACTOR, created.wakeVersion());
        assertThat(store.start(first).orElseThrow().origin()).isEqualTo(original);
        assertThat(created.submittedVersion()).isEqualTo(created.version());
        assertThat(tx.execute(s -> api.run(created.id(), USER, created.version()).getData()).sessionId()).isEqualTo(first);
        assertThat(store.start(first).orElseThrow().origin()).isEqualTo(original);
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='first' WHERE session_id=?", first);
        var later = tx.execute(s -> api.run(created.id(), USER, created.version()).getData());
        assertThat(later.sessionId()).isNotEqualTo(first);
        assertThat(store.start(later.sessionId()).orElseThrow().origin())
                .isEqualTo(new OpsStartOrigin(OpsStartOrigin.Kind.MANUAL_RUN, ACTOR, null));
        assertThat(api.plan(created.id(), USER).getData().configuration()).isEqualTo(later);
        var replay = tx.execute(s -> api.create(input, USER, key, null, null).getData());
        assertThat(replay).isEqualTo(api.submitted(key, USER).getData().plan());
        assertThat(replay.initializationSessionId()).isEqualTo(first);
        assertThat(replay.configuration()).isEqualTo(new Start(first, "first", "COMPLETED", null));
        jdbc.update("UPDATE ai_ops_plan SET version=version+1 WHERE id=?", created.id());
        var changed = api.submitted(key, USER).getData().plan();
        assertThat(changed.version()).isEqualTo(created.version() + 1);
        assertThat(changed.submittedVersion()).isEqualTo(created.version());
        assertThat(changed.configuration()).isEqualTo(replay.configuration());
        jdbc.update("UPDATE ai_ops_plan_submission SET submitted_version=NULL,configuration_session_id=NULL");
        var legacy = api.submitted(key, USER).getData().plan();
        assertThat(legacy.submittedVersion()).isNull();
        assertThat(legacy.configuration()).isNull();
        assertThat(legacy.initializationSessionId()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isEqualTo(2);
        verifyNoInteractions(chat);
    }

    @Test
    void manualSetupNeverBecomesTheCreationReceiptAndCannotBeRequestedByAnotherActor() {
        var probe = networkProbe("HTTP", "https://external.example/check");
        String key = "manual-configuration-2026";
        var input = new PlanInput("Manual", "Check status", null, List.of(), List.of(probe),
                true, false, List.of(), null, null, null, null, false);
        var plan = tx.execute(s -> api.create(input, USER, key, null, null).getData());
        assertThat(plan.configuration()).isNull();
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(99,'other','unused','USER',1)");
        assertThatThrownBy(() -> tx.execute(s -> api.run(plan.id(), new ActiveUser(99L, "other"), plan.version())))
                .isInstanceOf(BusinessException.class).hasMessage("ACCESS_DENIED");
        assertThat(store.latestConfiguration(plan.id())).isEmpty();
        var manual = tx.execute(s -> api.run(plan.id(), USER, plan.version()).getData());
        assertThat(api.plan(plan.id(), USER).getData().configuration()).isEqualTo(manual);
        assertThat(api.submitted(key, USER).getData()).isEqualTo(new PlanSubmission(plan, new Monitoring(1, 0)));
        assertThat(tx.execute(s -> api.create(input, USER, key, null, null).getData()).configuration()).isNull();
    }

    @Test
    void unprovenConfigurationCannotLaunchOrInheritPermissionsFromItsName() {
        var plan = managedPlan();
        var session = plan.initializationSessionId();
        jdbc.update("UPDATE ai_ops_start SET trigger_kind=NULL,requested_by=NULL,wake_version=NULL");
        worker.sweep();
        var row = store.start(session).orElseThrow();
        assertThat(row.status()).isEqualTo("CANCELLED");
        assertThat(row.runId()).isNull();
        assertThat(row.origin().kind()).isEqualTo(OpsStartOrigin.Kind.UNKNOWN);
        jdbc.update("UPDATE ai_ops_start SET status='WAITING',run_id='previous'");
        OpsChatAdmission.recordFirstAttempt(jdbc, session);
        assertThat(api.configuration(session, USER).getData().approvals()).isNull();
        assertThat(names(session, ACTOR, ChatExecutionMode.BUILD)).isEmpty();
        verifyNoInteractions(models, chat);
    }

    @Test
    void unknownStartupOutcomeStaysUnknownAndCannotBeLaunchedAgain() {
        var plan = managedPlan();
        var session = plan.initializationSessionId();
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='uncertain' WHERE session_id=?", session);
        persistRun(session, "uncertain", "UNKNOWN", true);
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,last_error,finished_at)
                VALUES('turn',?,?,'UNKNOWN','UNKNOWN',NOW(6))
                """, session, ACTOR);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,finished_at)
                VALUES('uncertain','turn',?,1,'UNKNOWN',NOW(6))
                """, session);
        worker.sweep();
        assertThat(store.start(session).orElseThrow().status()).isEqualTo("UNKNOWN");
        var receipt = tx.execute(s -> api.run(plan.id(), USER, plan.version()).getData());
        assertThat(receipt.sessionId()).isEqualTo(session);
        assertThat(receipt.runId()).isEqualTo("uncertain");
        assertThat(receipt.status()).isEqualTo("UNKNOWN");
        worker.sweep();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isOne();
        verifyNoInteractions(chat);
    }

    @Test
    void finishedConflictingRegistrationKeepsTheOriginalRunForInspectionWithoutAnotherLaunch() {
        var plan = managedPlan();
        var session = plan.initializationSessionId();
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='original' WHERE session_id=?", session);
        for (boolean wrongActor : List.of(false, true)) {
            tx.executeWithoutResult(txStatus -> {
                txStatus.setRollbackOnly();
                persistRun(session, "original", "FAILED", false);
                jdbc.update("""
                        INSERT INTO ai_chat_turn(id,session_id,user_id,status,finished_at)
                        VALUES('turn',?,?,'FAILED',NOW(6))
                        """, session, wrongActor ? ACTOR + 1 : ACTOR);
                jdbc.update("""
                        INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,finished_at)
                        VALUES('original','turn',?,?,'FAILED',NOW(6)),('unrelated','turn',?,3,'COMPLETED',NOW(6))
                        """, session, wrongActor ? 1 : 2, session);
                worker.sweep();
                assertThat(store.start(session).orElseThrow().status()).isEqualTo("RUNNING");
                jdbc.update("UPDATE ai_chat_run_snapshot SET finished=TRUE,status='WAITING_INPUT' WHERE run_id='original'");
                worker.sweep();
                assertThat(store.start(session).orElseThrow().status()).isEqualTo("RUNNING");
                jdbc.update("UPDATE ai_chat_run_snapshot SET status='FAILED' WHERE run_id='original'");
                worker.sweep();
                var receipt = new Start(session, "original", "UNKNOWN", "AI_OPS_CHAT_RUN_UNKNOWN");
                assertThat(store.startView(session)).contains(receipt);
                assertThat(api.run(plan.id(), USER, plan.version()).getData()).isEqualTo(receipt);
                worker.sweep();
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isOne();
            });
        }
        verifyNoInteractions(chat);
    }

    @Test
    void manualRunBeforeSweepReplacesATerminalOrphanOnlyOnce() throws Exception {
        var plan = managedPlan();
        String session = plan.initializationSessionId();
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='bound' WHERE session_id=?", session);
        persistRun(session, "bound", "INTERRUPTED", true);
        assertPlanChanged(() -> api.run(plan.id(), USER, plan.version() + 1));
        assertThat(store.start(session).orElseThrow().status()).isEqualTo("RUNNING");
        Callable<Start> run = () -> tx.execute(s -> api.run(plan.id(), USER, plan.version()).getData());
        var results = race(run, run);
        assertThat(results.get(0)).isEqualTo(results.get(1));
        assertThat(results.get(0).sessionId()).isNotEqualTo(session);
        assertThat(results.get(0).status()).isEqualTo("PENDING");
        assertThat(store.start(session).orElseThrow().view())
                .isEqualTo(new Start(session, "bound", "INTERRUPTED", "AI_OPS_CHAT_RUN_INTERRUPTED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Integer.class)).isEqualTo(2);
        verifyNoInteractions(models, chat);
    }

    @Test
    void orphanRecoveryIgnoresUnknownMismatchedUnfinishedAndRegisteredRuns() {
        var plan = managedPlan();
        String session = plan.initializationSessionId();
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='bound' WHERE session_id=?", session);
        var original = new Start(session, "bound", "RUNNING", null);
        persistRun(session, "other", "INTERRUPTED", true);
        for (String state : List.of("absent", "foreign", "unfinished", "UNKNOWN", "RUNNING", "STOPPING",
                "WAITING_INPUT", "turn", "attempt")) {
            tx.executeWithoutResult(s -> {
                s.setRollbackOnly();
                switch (state) {
                    case "absent" -> { }
                    case "foreign" -> persistRun("foreign", "bound", "FAILED", true);
                    case "unfinished" -> persistRun(session, "bound", "FAILED", false);
                    case "turn" -> {
                        persistRun(session, "bound", "INTERRUPTED", true);
                        jdbc.update("""
                                INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id)
                                VALUES('turn',?,?,'RUNNING','bound')
                                """, session, ACTOR);
                    }
                    case "attempt" -> {
                        persistRun(session, "bound", "INTERRUPTED", true);
                        jdbc.update("""
                                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                                VALUES('bound','turn',?,1,'SUSPENDED')
                                """, session);
                    }
                    default -> persistRun(session, "bound", state, true);
                }
                worker.sweep();
                assertThat(store.start(session).orElseThrow().view()).as(state).isEqualTo(original);
                assertThat(api.run(plan.id(), USER, null).getData()).as(state).isEqualTo(original);
            });
        }
        verifyNoInteractions(models, chat);
    }

    @Test
    void recoveredFirstSnapshotCannotCloseAResumedTurnEvenWithoutItsOriginalAttempt() {
        var plan = managedPlan();
        String session = plan.initializationSessionId();
        var waits = new OpsApprovalWait(store, session);
        waits.collector("first", 1);
        waits.collector("second", 2);
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING'");
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='INTERRUPTED' WHERE run_id='run-first'");
        jdbc.update("UPDATE ai_chat_turn SET status='RUNNING',approval_task_id=NULL");
        jdbc.update("UPDATE ai_chat_run_attempt SET status='RUNNING' WHERE run_id='run-second'");
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='RUNNING',finished=FALSE WHERE run_id='run-second'");
        worker.sweep();
        var current = tx.execute(s -> api.run(plan.id(), USER, plan.version()).getData());
        assertThat(current).isEqualTo(new Start(session, "run-second", "RUNNING", null));

        // A pre-turn-tracking handoff can have only the continuation linking it to the first run.
        jdbc.update("DELETE FROM ai_chat_run_attempt WHERE run_id='run-first'");
        worker.sweep();
        assertThat(store.start(session).orElseThrow().status()).isEqualTo("RUNNING");
        assertThat(tx.execute(s -> api.run(plan.id(), USER, null).getData()).sessionId()).isEqualTo(session);
        verifyNoInteractions(models, chat);
    }

    @Test
    void expiredClaimCannotBindOrCloseTheStartEvenBeforeAnotherWorkerClaimsIt() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        var plan = create(plan(null, List.of(), List.of(probe)));
        var session = plan.initializationSessionId();
        doAnswer(call -> {
            assertThat(jdbc.update("""
                    UPDATE ai_ops_start SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6))
                    WHERE session_id=? AND status='STARTING'
                    """, session)).isOne();
            BiConsumer<String, String> bind = call.getArgument(3);
            bind.accept("late-run", session);
            return null;
        }).when(chat).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());
        worker.sweep();
        verify(chat).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());
        var expired = store.start(session).orElseThrow();
        assertThat(expired.runId()).isNull();
        assertThat(expired.status()).isEqualTo("STARTING");
        assertThat(expired.token()).isNotBlank();
    }

    @Test
    void expiredWorkerCannotOverwriteTheReclaimedStartOrCloseItOnFailure() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        var session = create(plan(null, List.of(), List.of(probe))).initializationSessionId();
        var claims = new java.util.ArrayList<String>();
        doAnswer(call -> {
            BiConsumer<String, String> bind = call.getArgument(3);
            claims.add(store.start(session).orElseThrow().token());
            if (claims.size() == 1) {
                jdbc.update("UPDATE ai_ops_start SET lease_until=TIMESTAMPADD(SECOND,-1,NOW(6)) WHERE session_id=?", session);
                worker.sweep();
                assertThatThrownBy(() -> bind.accept("late", session)).isInstanceOf(BusinessException.class);
                throw new IllegalStateException("Late failure");
            }
            bind.accept("winner", session);
            return null;
        }).when(chat).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());
        worker.sweep();
        assertThat(claims).hasSize(2).doesNotHaveDuplicates().doesNotContainNull();
        assertThat(store.start(session).orElseThrow().view()).isEqualTo(new Start(session, "winner", "RUNNING", null));
    }

    @Test
    void projectionUsesTheActualFirstAttemptAndItsActorRegardlessOfTheSessionName() {
        var session = "opaque";
        jdbc.update("UPDATE ai_ops_start SET session_id=?,status='RUNNING',run_id='one' WHERE session_id=?",
                session, managedPlan().initializationSessionId());
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES('turn',?,?,'COMPLETED')",
                session, ACTOR + 1);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('one','turn',?,1,'COMPLETED')
                """, session);
        var event = new ChatTurnChangedEvent("turn", session, "COMPLETED", null, null, null, null);
        worker.onTurnChanged(event);
        assertThat(store.start(session).orElseThrow().status()).isEqualTo("RUNNING");
        jdbc.update("UPDATE ai_chat_turn SET user_id=? WHERE id='turn'", ACTOR);
        jdbc.update("UPDATE ai_chat_run_attempt SET attempt_no=2 WHERE run_id='one'");
        worker.onTurnChanged(event);
        assertThat(store.start(session).orElseThrow().status()).isEqualTo("RUNNING");
        jdbc.update("UPDATE ai_chat_run_attempt SET attempt_no=1 WHERE run_id='one'");
        worker.onTurnChanged(event);
        assertThat(store.start(session).orElseThrow().status()).isEqualTo("COMPLETED");
    }

    @Test
    void callbacksAndEvidenceUseTheBusinessRowsEvenWithUnrelatedNames() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        var plan = create(plan(null, List.of(), List.of(probe)));
        sample(probe, 0, 503, BASE);
        var incident = incidents.list(plan.id(), null, 10).get(0);
        jdbc.update("UPDATE ai_ops_incident SET session_id='event' WHERE id=?", incident.id());
        jdbc.update("UPDATE ai_ops_start SET session_id='event',status='RUNNING',run_id='first' WHERE incident_id=?",
                incident.id());
        jdbc.update("UPDATE ai_ops_start SET session_id='setup',status='RUNNING',run_id='second' WHERE incident_id IS NULL");
        OpsChatAdmission.recordFirstAttempt(jdbc, "event");
        OpsChatAdmission.recordFirstAttempt(jdbc, "setup");
        assertThat(names("setup", ACTOR, ChatExecutionMode.BUILD))
                .containsExactlyInAnyOrder("describeOpsPlan", "readOpsNetworkProbe");
        assertThat(names("event", ACTOR, ChatExecutionMode.BUILD))
                .containsExactlyInAnyOrder("readOpsIncident", "readOpsNetworkProbe");
        assertThat(context.findBySession("event").orElseThrow().incidentId()).isEqualTo(incident.id());
        assertThat(context.findBySession(incident.sessionId())).isEmpty();
        assertThat(tools.callbacks(new AiToolContext(ACTOR, null, plan.initializationSessionId(),
                new AiToolContext.Global()))).isEmpty();
        jdbc.update("DELETE FROM ai_ops_start WHERE session_id='event'");
        assertThat(names("event", ACTOR, ChatExecutionMode.BUILD)).isEmpty();
    }

    @Test
    void workerBindsBeforeModelToolsAndReconcilesCrashWindows() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        long another = networkProbe("HTTP", "https://external.example/another");
        Plan plan = create(plan(null, List.of(), List.of(probe, another)));
        var trigger = sample(probe, 0, 503, BASE);
        String investigation = incidents.list(plan.id(), null, 10).get(0).sessionId();
        doAnswer(call -> {
            AiChatRequest request = call.getArgument(0);
            String sid = request.getSessionId();
            String run = "run-" + (sid.equals(investigation) ? "incident" : "config");
            jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,'Operation',1)", sid, ACTOR);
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
        var reader = tools.new IncidentRead(linkedContext(investigation));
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
        Start interrupted = tx.execute(status -> api.run(plan.id(), USER, null).getData());
        jdbc.update("""
                UPDATE ai_ops_start SET status='STARTING', lease_until=?,claim_token='abandoned'
                WHERE session_id=?
                """, LocalDateTime.now().minusMinutes(1), interrupted.sessionId());
        persistRun(interrupted.sessionId(), "orphan-admission", "INTERRUPTED", true);
        worker.sweep();
        assertThat(store.start(interrupted.sessionId()).orElseThrow().error()).isEqualTo("AI_OPS_ADMISSION_INTERRUPTED");
        assertThat(store.start(interrupted.sessionId()).orElseThrow().runId()).isNull();
        verify(chat, times(2)).startOperationsRun(any(), eq(ACTOR), eq("ai-ops"), any());

        Start noModel = tx.execute(status -> api.run(plan.id(), USER, null).getData());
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
        long plan = create(input).id();
        var cause = sample(auxiliary, 0, 200, BASE.minusMinutes(1));
        sample(probe, 0, 503, BASE);
        Incident row = incidents.list(plan, "a", 10).get(0);
        assertThat(row.observationAgentId()).isEqualTo("vantage");
        var binding = new AiOpsRepairScope.Binding(ACTOR, row.sessionId(), plan, row.id(), "a", 7);
        assertThat(context.resolveRepairScope(binding, true)).isEmpty();
        OpsChatAdmission.bind(jdbc, row.sessionId(), "bound-run");
        assertThat(context.resolveRepairScope(binding, true)).get().satisfies(scope ->
                assertThat(scope.probeVersions()).containsExactlyInAnyOrderEntriesOf(Map.of(probe, 0L, auxiliary, 0L)));
        assertThat(context.resolveRepairScope(new AiOpsRepairScope.Binding(ACTOR, row.sessionId(), plan, row.id(),
                "vantage", 99), true)).isEmpty();

        var reader = tools.new IncidentRead(linkedContext(row.sessionId()));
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
    void hostCallbacksKeepTheirIncidentAndRecheckBeforeAccessAndBeforeReturningData() {
        long probe = networkProbe("HTTP", "https://external.example/health");
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("a"));
        when(acl.activeGeneration(ACTOR, "a")).thenReturn(OptionalLong.of(7));
        when(acl.isActiveGeneration(ACTOR, "a", 7)).thenReturn(true);
        host("a", 7);
        var plan = create(new PlanInput("Watch", "Watch a", "agent", List.of("a"), List.of(probe),
                true, false, List.of(), null, null, List.of(new NetworkBinding(probe, "a"))));
        sample(probe, 0, 503, BASE);
        var row = incidents.list(plan.id(), "a", 10).get(0);
        String sid = row.sessionId();
        OpsChatAdmission.bind(jdbc, sid, "first");
        var links = ChatSessionLinks.read(jdbc, sid);
        var actor = new AiToolContext(ACTOR, "ip", sid, new AiToolContext.Global(), ChatExecutionMode.PLAN, links);
        var session = new AiChatSession();
        session.setId(sid);
        session.setUserId(ACTOR);
        var sessions = mock(AiChatSessionRepository.class);
        when(sessions.findById(sid)).thenReturn(Optional.of(session));
        var resolver = mock(WorkspaceTargetResolver.class);
        var proof = new ResourceScope("resource", ResourceType.HOST, "a", 7, ACTOR, "ip",
                List.of(new ResourceScope.HostTarget("a", 7)));
        var captured = new AiToolContext(ACTOR, "ip", sid, new AiToolContext.Hosts(new HostSelection(List.of(proof))));
        when(resolver.capture(session, List.of("a"), ACTOR, "ip")).thenReturn(new WorkspaceTargetResolver.Capture(null, captured));
        var bound = captured.withExecutionMode(ChatExecutionMode.PLAN).withLinks(links);
        var reads = mock(ScopedReadToolFactory.class);
        var operations = mock(ScopedOperationCallbacks.class);
        var read = mock(ToolCallback.class);
        var operation = mock(ToolCallback.class);
        when(reads.createBound(bound)).thenReturn(new ToolCallback[]{read});
        when(operations.callbacks(bound)).thenReturn(new ToolCallback[]{operation});
        var provider = new AiOpsComposition().aiOpsChatOperationProvider(context, sessions, resolver, operations, reads);
        assertThat(provider.resolve(actor.withLinks(ChatSessionLinks.NONE))).isEmpty();
        var callbacks = provider.resolve(actor).orElseThrow();
        when(read.call("{}")).thenReturn("visible").thenAnswer(call -> {
            jdbc.update("UPDATE ai_ops_start SET trigger_kind=NULL WHERE session_id=?", sid);
            return "withheld";
        });
        assertThat(callbacks.reads()[0].call("{}")).isEqualTo("visible");
        jdbc.update("UPDATE ai_chat_run_attempt SET attempt_no=2 WHERE run_id='first'");
        var denied = ServerToolInvocation.capture("before", actor, "executeScript", () -> callbacks.operations()[0].call("{}"));
        assertThat(denied.failure()).isInstanceOf(BusinessException.class);
        assertThat(denied.outcome().code()).isEqualTo("INCIDENT_HOST_SCOPE_UNAVAILABLE");
        var binding = new AiOpsRepairScope.Binding(ACTOR, sid, plan.id(), row.id(), "a", 7);
        assertThat(context.resolveRepairScope(binding, true)).isEmpty();
        jdbc.update("UPDATE ai_chat_run_attempt SET attempt_no=1 WHERE run_id='first'");
        assertThat(context.resolveRepairScope(binding, true)).isPresent();
        var withheld = ServerToolInvocation.capture("after", actor, "readHost", () -> callbacks.reads()[0].call("{}"));
        assertThat(withheld.failure()).isInstanceOf(BusinessException.class);
        assertThat(withheld.outcome()).isNull();
        assertThat(context.resolveRepairScope(binding, true)).isEmpty();
        assertThat(provider.resolve(actor)).isEmpty();
        jdbc.update("UPDATE ai_ops_start SET trigger_kind='INCIDENT',run_id='other' WHERE session_id=?", sid);
        assertThatThrownBy(() -> callbacks.operations()[0].call("{}")).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_ops_start SET run_id='first' WHERE session_id=?", sid);
        when(acl.isActiveGeneration(ACTOR, "a", 7)).thenReturn(false);
        assertThatThrownBy(() -> callbacks.operations()[0].call("{}")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(operation);
        verify(read, times(2)).call("{}");
    }

    @Test
    void linkedMonitorReceiptRequiresMembershipAtMeasurementStartAfterSameGenerationRejoin() {
        String key = "linked-cluster-rejoin-2026";
        long probe = networkProbe("HTTP", "https://external.example/bound");
        host("a", 7);
        when(acl.activeGeneration(ACTOR, "a")).thenReturn(OptionalLong.of(7));
        String join = "INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(9,'a',?)";
        jdbc.update(join, BASE.minusMinutes(1));
        var input = new PlanInput("Watch", "Check status", "cluster", List.of("9"), List.of(probe), true,
                false, List.of(), null, null, List.of(new NetworkBinding(probe, "a")), List.of(), false);
        tx.executeWithoutResult(s -> api.create(input, USER, key, null, null));
        String run = """
                INSERT INTO monitor_probe_run(probe_id,probe_version,run_intent,scheduled_for,status,reading_valid,
                    trusted,started_at,finished_at,result_json)
                VALUES(?,0,'SCHEDULED',?,'HEALTHY',TRUE,TRUE,?,?,
                    '{"status_code":{"key":"status_code","value":200,"unit":"code"}}')
                """;
        jdbc.update(run, probe, BASE, BASE, BASE.plusSeconds(5));
        assertThat(api.submitted(key, USER).getData().monitoring()).isEqualTo(new Monitoring(1, 1));
        jdbc.update("DELETE FROM cluster_agent WHERE cluster_id=9 AND agent_id='a'");
        assertThat(api.submitted(key, USER).getData().monitoring()).isEqualTo(new Monitoring(0, 0));
        // The old run finished after re-entry, but started under the previous membership.
        jdbc.update(join, BASE.plusSeconds(2));
        assertThat(api.submitted(key, USER).getData().monitoring()).isEqualTo(new Monitoring(1, 0));
        var fresh = BASE.plusMinutes(1);
        jdbc.update(run, probe, fresh, fresh, fresh.plusSeconds(1));
        assertThat(api.submitted(key, USER).getData().monitoring()).isEqualTo(new Monitoring(1, 1));
        verifyNoInteractions(monitor, chat);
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
        long plan = create(input).id();
        assertThat(api.monitors(plan).getData()).extracting(PlanMonitor::triggerEligible).containsExactly(true, true);

        when(members.findByAgentId("a")).thenReturn(List.of());
        jdbc.update("DELETE FROM cluster_agent WHERE cluster_id=9 AND agent_id='a'");
        assertThat(api.monitors(plan).getData())
                .extracting(PlanMonitor::probeId, PlanMonitor::enabled, PlanMonitor::triggerEligible)
                .containsExactly(tuple(bound, true, false), tuple(website, true, true));
        sample(bound, 0, 503, BASE);
        sample(website, 0, 503, BASE);
        assertThat(incidents.list(plan, null, 10)).extracting(Incident::probeId).containsExactly(website);

        when(members.findByAgentId("a")).thenReturn(List.of(member));
        when(acl.isActiveGeneration(ACTOR, "a", 7)).thenReturn(false);
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'a')");
        jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id='a'");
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
        Plan plan = create(new PlanInput("Availability", "Investigate HTTP errors", null,
                List.of(), List.of(), true, false, List.of(), null, null, null, List.of(target)));
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='reuse-config' WHERE session_id=?",
                plan.initializationSessionId());
        OpsChatAdmission.recordFirstAttempt(jdbc, plan.initializationSessionId());
        var scope = new AiToolContext(ACTOR, "ai-ops", plan.initializationSessionId(), new AiToolContext.Global())
                .withLinks(ChatSessionLinks.read(jdbc, plan.initializationSessionId()));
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
        var plan = create(new PlanInput("Availability", "Observe latency", null,
                List.of(), List.of(), true, false, List.of(), null, null, null, List.of(target)));
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='source-config' WHERE session_id=?",
                plan.initializationSessionId());
        OpsChatAdmission.recordFirstAttempt(jdbc, plan.initializationSessionId());
        var actor = linkedContext(plan.initializationSessionId());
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
        var plan = create(plan("agent", List.of("a", "b"), List.of()));
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='partial' WHERE session_id=?",
                plan.initializationSessionId());
        OpsChatAdmission.recordFirstAttempt(jdbc, plan.initializationSessionId());
        var actor = linkedContext(plan.initializationSessionId());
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
        Plan plan = create(plan("agent", List.of("a"), List.of()));
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='trial-config' WHERE session_id=?",
                plan.initializationSessionId());
        OpsChatAdmission.recordFirstAttempt(jdbc, plan.initializationSessionId());
        var scope = linkedContext(plan.initializationSessionId());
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

        Plan plan = create(plan("cluster", List.of("9"), List.of()));
        long id = plan.id();
        Rule rule = tx.execute(status -> api.createRule(id, rule(70), USER).getData());
        assertThat(rule.instances()).extracting(Instance::agentId).containsExactly("a");
        long aProbe = rule.instances().get(0).probeId();
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED',run_id='test-config' WHERE session_id=?",
                plan.initializationSessionId());
        OpsChatAdmission.recordFirstAttempt(jdbc, plan.initializationSessionId());
        AiToolContext scope = linkedContext(plan.initializationSessionId());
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
        assertThatThrownBy(() -> targets.generations(input, ACTOR)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo("AI_OPS_TARGET_LIMIT"));
    }

    @Test
    void relatedRulesAddEvidenceToAnExistingSessionAndEachFiringVersionMustRecover() {
        Plan plan = managedPlan();
        Rule anchor = tx.execute(s -> api.createRule(plan.id(), rule(70), USER).getData());
        Rule sibling = tx.execute(s -> api.createRule(plan.id(), rule(70), USER).getData());
        shellSample(anchor, "a", 0, 80., BASE);
        Incident initial = incidents.list(plan.id(), "a", 20).get(0);
        OpsChatAdmission.bind(jdbc, plan.initializationSessionId(), "setup");
        var writer = tools.new RuleWrite(linkedContext(plan.initializationSessionId()));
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
        Plan separate = create(plan("agent", List.of("a"), List.of()));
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

    private Plan create(PlanInput input) {
        return tx.execute(s -> api.create(input, USER, null, null, null).getData());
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
        return create(plan("agent", List.of("a", "b"), List.of()));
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
        var context = new AiToolContext(actor, "ai-ops", session, new AiToolContext.Global(), mode,
                ChatSessionLinks.read(jdbc, session));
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
