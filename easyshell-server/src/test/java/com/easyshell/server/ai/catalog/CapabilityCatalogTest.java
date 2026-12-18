package com.easyshell.server.ai.catalog;

import com.easyshell.server.ai.action.FormalInvestigation;
import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.catalog.CapabilityCatalog.Effect;
import com.easyshell.server.ai.catalog.CapabilityCatalog.Group;
import com.easyshell.server.ai.catalog.CapabilityCatalog.Reason;
import com.easyshell.server.ai.catalog.CapabilityCatalog.Scope;
import com.easyshell.server.ai.catalog.CapabilityCatalog.State;
import com.easyshell.server.ai.catalog.NativeGroups.Topic;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.knowledge.external.ExternalKnowledge;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgent;
import com.easyshell.server.ai.resource.ResourceAgentRepository;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.ChatTurnService;
import com.easyshell.server.ai.service.ProviderConnectionService;
import com.easyshell.server.ai.tool.HostListTool;
import com.easyshell.server.ai.tool.KnowledgeBaseTool;
import com.easyshell.server.ai.tool.MonitoringTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.CurrentUserArgumentResolver;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CapabilityCatalogTest {
    private static final String PATH = "/api/v1/ai/capabilities";
    private final UserRepository accounts = mock(UserRepository.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final ResourceAgentRepository resources = mock(ResourceAgentRepository.class);
    private JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ChatTurnService turns = mock(ChatTurnService.class);
    private final AiChatRuns runs = mock(AiChatRuns.class);
    private final ProviderConnectionService connections = mock(ProviderConnectionService.class);
    private final OrchestratorEngine engine = mock(OrchestratorEngine.class);
    private final McpChatTools mcp = mock(McpChatTools.class);
    private final HostListTool hosts = new HostListTool(null, null, null, null);
    private final UsernamePasswordAuthenticationToken actor = new UsernamePasswordAuthenticationToken(9L, null, List.of());
    private final AiChatSession session = new AiChatSession();
    private final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
    private final LiteUserAccess users = new LiteUserAccess(accounts);
    private final CatalogModels models = new CatalogModels(connections, mock(SystemConfigRepository.class), new SensitiveDataFilter());
    private CapabilityCatalog catalog;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var user = new User();
        user.setId(9L);
        user.setStatus(1);
        when(accounts.findById(9L)).thenReturn(Optional.of(user));
        session.setId("chat");
        session.setUserId(9L);
        session.setTitle("private-title");
        when(sessions.findById("chat")).thenReturn(Optional.of(session));
        when(turns.current("chat")).thenReturn(new ChatTurnService.Turn("turn", "chat", 9L, "COMPLETED",
                null, null, null, null, null, null, null));
        when(turns.attempts("turn")).thenReturn(List.of(
                new ChatTurnService.Attempt("r1", "turn", "chat", 1, "COMPLETED", 7L, null, null, null)));
        beans.registerSingleton("hosts", hosts);
        beans.registerSingleton("metrics", mock(MonitoringTool.class));
        beans.registerSingleton("mcp", mcp);
        when(connections.resolveRuntime(any(), any())).thenReturn(new ProviderConnectionService.Runtime(
                "conn_test", "private-name", "OLLAMA", "NONE", "private-url", "private-token", 2L,
                "test-model", null, null, null, com.easyshell.server.ai.service.ModelCapabilities.UNKNOWN));
        catalog = catalogWith(runs, Optional.empty());
        mvc = MockMvcBuilders.standaloneSetup(new CapabilityController(catalog))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver(users))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private CapabilityCatalog catalogWith(AiChatRuns runStore, Optional<SharedReadRegistration> reads) {
        return new CapabilityCatalog(new AiSessionAccess(sessions, users), resources, jdbc,
                runStore, turns, models, new NativeGroups(beans), engine, reads);
    }

    @Test
    void rejectsAnonymousAgentsDisabledUsersAndInvalidSessionsBeforeAnyPreview() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).principal(new UsernamePasswordAuthenticationToken("agent", null, List.of())))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).principal(new UsernamePasswordAuthenticationToken(10L, null, List.of())))
                .andExpect(status().isForbidden());
        mvc.perform(get(PATH).principal(actor).param("sessionId", " ")).andExpect(status().isBadRequest());
        mvc.perform(get(PATH).principal(actor).param("sessionId", "missing")).andExpect(status().isNotFound());
        verifyNoInteractions(runs, turns, resources, connections, engine, mcp);
    }

    @Test
    void unstartedPreviewUsesOnlyInstalledSourcesAndNeverCreatesARunOrInspectsMcp() throws Exception {
        var response = mvc.perform(get(PATH).principal(actor)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.scope").value("NEW"))
                .andExpect(jsonPath("$.data.attempts").isEmpty())
                .andExpect(jsonPath("$.data.groups.length()").value(3))
                .andExpect(jsonPath("$.data.groups[2].state").value("CONDITIONAL"))
                .andReturn().getResponse().getContentAsString();
        assertFalse(response.contains("private-"));
        verifyNoInteractions(sessions, runs, turns, engine, mcp);
    }

    @Test
    void storedSettingsAndRegisteredReadCallbacksWinOverForgedAuthorityAndOtherRuns() throws Exception {
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("PLAN", true, null));
        when(turns.attempts("turn")).thenReturn(List.of(
                new ChatTurnService.Attempt("r1", "turn", "chat", 1, "FAILED", 7L, "private-error", null, null),
                new ChatTurnService.Attempt("r2", "turn", "other", 2, "RUNNING", null, null, null, null)));
        var context = new AiToolContext(9L, "127.0.0.1", "chat", new AiToolContext.Global(), ChatExecutionMode.PLAN);
        var callbacks = ToolCallbacks.from(hosts.forUser(9L, context.sourceIp()));
        when(engine.executionCallbacks(context, false, "expert")).thenReturn(callbacks);
        var response = mvc.perform(get(PATH).principal(actor).param("sessionId", "chat").param("userId", "5")
                        .param("mode", "BUILD").param("targetAgentIds", "foreign-host").param("enableTools", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("PLAN"))
                .andExpect(jsonPath("$.data.toolsEnabled").value(true))
                .andExpect(jsonPath("$.data.groups[0].key").value("HOSTS"))
                .andExpect(jsonPath("$.data.groups[0].state").value("EXPECTED"))
                .andExpect(jsonPath("$.data.groups[1].state").value("CONDITIONAL"))
                .andExpect(jsonPath("$.data.attempts.length()").value(1))
                .andExpect(jsonPath("$.data.attempts[0].runId").value("r1"))
                .andReturn().getResponse().getContentAsString();
        assertFalse(response.contains("private-"));
        assertFalse(response.contains("foreign-host"));
        verify(runs).deliverySettings("chat", "r1");
        verifyNoMoreInteractions(runs);
        verify(engine).executionCallbacks(context, false, "expert");
        verifyNoMoreInteractions(engine);
        verifyNoInteractions(mcp);
    }

    @Test
    void sessionOwnerCannotInheritSettingsFromAnotherActor() {
        when(turns.current("chat")).thenReturn(new ChatTurnService.Turn("turn", "chat", 3L, "COMPLETED",
                null, null, null, null, null, null, null));
        assertConditional(Reason.SETTINGS);
        verifyNoInteractions(runs, engine, mcp);
    }

    @Test
    void liveTurnRequiresItsLatestDurableAttemptInTheSameSessionAndTurn() {
        when(turns.current("chat")).thenReturn(new ChatTurnService.Turn("turn", "chat", 9L, "RUNNING",
                "r2", null, null, null, null, null, null));
        var prior = new ChatTurnService.Attempt("r1", "turn", "chat", 1, "SUSPENDED", null, null, null, null);
        when(turns.attempts("turn")).thenReturn(List.of(prior,
                new ChatTurnService.Attempt("r2", "other", "chat", 2, "RUNNING", null, null, null, null)));
        assertConditional(Reason.SETTINGS);
        when(turns.attempts("turn")).thenReturn(List.of());
        assertConditional(Reason.SETTINGS);
        verifyNoInteractions(runs);

        when(turns.attempts("turn")).thenReturn(List.of(prior,
                new ChatTurnService.Attempt("r2", "turn", "chat", 2, "RUNNING", null, null, null, null)));
        when(runs.deliverySettings("chat", "r2")).thenReturn(settings("PLAN", false, null));
        assertConditional(Reason.TOOLS);
        verify(runs).deliverySettings("chat", "r2");
        verifyNoMoreInteractions(runs);
    }

    @Test
    void staleDurableTurnCannotBorrowLiveOrRecentSettingsFromAReplacementRun() {
        var store = new AiChatRuns();
        var preview = catalogWith(store, Optional.empty());
        var foreign = new AiChatRuns.DeliverySettings("foreign-provider", "foreign-model", List.of("foreign-host"),
                "BUILD", "foreign-agent", true);
        var finalized = new CompletableFuture<Void>();
        var replacement = store.start("chat", Flux.empty(), finalized, () -> null, ignored -> {}, foreign);
        try {
            assertTrue(store.isActive(replacement.runId()));
            assertEquals(foreign, store.deliverySettings("chat", replacement.runId()));
            assertNull(store.deliverySettings("chat", null));
            assertNull(store.deliverySettings("chat", " "));
            assertNoBorrowedSettings(preview.preview(9L, "ip", "chat"));
        } finally {
            finalized.complete(null);
        }
        assertFalse(store.isActive(replacement.runId()));
        assertEquals(foreign, store.deliverySettings("chat", replacement.runId()));
        assertNoBorrowedSettings(preview.preview(9L, "ip", "chat"));
        verify(connections, times(2)).resolveRuntime(null, null);
        verify(connections, never()).resolveRuntime("foreign-provider", "foreign-model");
        verifyNoInteractions(engine, mcp);
    }

    private void assertNoBorrowedSettings(CapabilityCatalog.Preview result) {
        assertNull(result.mode());
        assertNull(result.toolsEnabled());
        assertEquals(Scope.GLOBAL, result.scope());
        assertEquals(List.of("r1"), result.attempts().stream().map(CapabilityCatalog.Attempt::runId).toList());
        assertTrue(result.groups().stream().allMatch(group -> group.reason() == Reason.SETTINGS));
    }

    @Test
    void absentSettingsDisabledToolsAndExplicitEmptySelectionsDoNotWidenToGlobal() {
        assertConditional(Reason.SETTINGS);
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("BUILD", false, null));
        assertConditional(Reason.TOOLS);
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("BUILD", true, List.of()));
        var selection = catalog.preview(9L, "ip", "chat");
        assertEquals(Scope.SELECTION, selection.scope());
        assertTrue(selection.groups().stream().allMatch(group -> group.state() == State.CONDITIONAL));
        session.setWorkspaceClusterId(3L);
        assertEquals(Scope.CLUSTER, catalog.preview(9L, "ip", "chat").scope());
        session.setResourceAgentId("stale");
        assertEquals(Scope.UNAVAILABLE, catalog.preview(9L, "ip", "chat").scope());
        verifyNoInteractions(engine, mcp);
    }

    @Test
    void historyDoesNotInheritOtherActorsOrDelegatesSettings() {
        session.setUserId(3L);
        assertConditional(Reason.HISTORY);
        session.setUserId(9L);
        session.setParentSessionId("parent");
        assertConditional(Reason.HISTORY);
        verifyNoInteractions(engine, mcp, runs);
    }

    @Test
    void registeredReviewReaderNeverRestoresNormalChatOrExternalCapabilities() {
        SharedReadRegistration reader = stored -> stored == session;
        beans.registerSingleton("shared", reader);
        var withReads = catalogWith(runs, Optional.of(reader));
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("PLAN", true, null));
        var result = withReads.preview(9L, "ip", "chat");
        assertEquals(Scope.REVIEW, result.scope());
        assertEquals(List.of("SITE"), result.groups().stream().filter(group -> group.state() == State.EXPECTED)
                .map(CapabilityCatalog.Group::key).toList());
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("PLAN", false, null));
        assertTrue(withReads.preview(9L, "ip", "chat").groups().stream()
                .allMatch(group -> group.reason() == Reason.TOOLS));
        verifyNoInteractions(engine, mcp);
    }

    @Test
    void installedActionsRemainConditionalAndPreviewNeverPreparesATurnOrContactsASource() {
        var investigation = mock(FormalInvestigation.class);
        var external = mock(ExternalKnowledge.class);
        var reads = mock(AssistantTools.class);
        beans.registerSingleton("investigation", investigation);
        beans.registerSingleton("external", external);
        beans.registerSingleton("shared", reads);
        beans.registerSingleton("knowledge", new KnowledgeBaseTool(null));
        catalog = catalogWith(runs, Optional.of(reads));
        var scan = new Group("INVESTIGATION", Effect.PREPARE, State.CONDITIONAL, Reason.BUILD_FORM);
        var lookup = new Group("EXTERNAL", Effect.OUTBOUND, State.CONDITIONAL, Reason.EXTENSION);
        var actions = List.of(scan, lookup);
        assertTrue(catalog.preview(9L, "ip", null).groups().containsAll(actions));
        assertConditional(Reason.SETTINGS);
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("BUILD", true, List.of("host")));
        var selected = catalog.preview(9L, "ip", "chat");
        assertTrue(selected.groups().containsAll(actions));
        assertSharedReads(selected, Scope.SELECTION);
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("PLAN", true, List.of("host")));
        assertTrue(catalog.preview(9L, "ip", "chat").groups().containsAll(actions));
        when(reads.reviewOnly(session)).thenReturn(true);
        var review = catalog.preview(9L, "ip", "chat");
        assertSharedReads(review, Scope.REVIEW);
        assertTrue(review.groups().stream().filter(g -> g.effect() != Effect.READ)
                .allMatch(g -> g.reason() == Reason.REVIEW));
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("BUILD", false, null));
        assertConditional(Reason.TOOLS);
        session.setUserId(5L);
        assertConditional(Reason.HISTORY);
        verify(reads, atLeastOnce()).reviewOnly(session);
        verifyNoMoreInteractions(reads);
        verifyNoInteractions(investigation, external, mcp, engine);
    }

    @Test
    void emptySelectionsKeepOnlySharedReadsAndNeverEnableGlobalOrExternalTools() {
        SharedReadRegistration reads = stored -> false;
        beans.registerSingleton("shared", reads);
        beans.registerSingleton("knowledge", new KnowledgeBaseTool(null));
        var external = mock(ExternalKnowledge.class);
        beans.registerSingleton("external", external);
        catalog = catalogWith(runs, Optional.of(reads));
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("BUILD", true, List.of()));
        var empty = catalog.preview(9L, "ip", "chat");
        assertSharedReads(empty, Scope.SELECTION);
        assertTrue(empty.groups().containsAll(List.of(
                new Group("HOSTS", Effect.READ, State.CONDITIONAL, Reason.TARGET),
                new Group("MCP", Effect.OUTBOUND, State.CONDITIONAL, Reason.EXTENSION),
                new Group("EXTERNAL", Effect.OUTBOUND, State.CONDITIONAL, Reason.EXTENSION))));
        session.setWorkspaceClusterId(3L);
        assertSharedReads(catalog.preview(9L, "ip", "chat"), Scope.CLUSTER);
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("BUILD", false, List.of()));
        assertConditional(Reason.TOOLS);
        verifyNoInteractions(engine, mcp, external, resources);
    }

    @Test
    void sharedReadsDoNotRequireGlobalExecutionOrQualifyAMalformedOrStaleSelection() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count)
                VALUES('chat',9,'chat',0),('ops_config_1',9,'ordinary',0),('opaque',9,'setup',0)
                """);
        SharedReadRegistration reads = stored -> false;
        beans.registerSingleton("shared", reads);
        beans.registerSingleton("knowledge", new KnowledgeBaseTool(null));
        catalog = catalogWith(runs, Optional.of(reads));
        for (var targets : List.of(List.of(" "), List.of("host", "host"))) {
            when(runs.deliverySettings("chat", "r1")).thenReturn(settings("BUILD", true, targets));
            assertConditional(Reason.TARGET);
        }
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("PLAN", true, null));
        session.setWorkspaceClusterId(3L);
        assertSharedReads(catalog.preview(9L, "ip", "chat"), Scope.CLUSTER);
        session.setResourceAgentId("resource");
        assertConditional(Reason.TARGET);
        var host = mock(ResourceAgent.class);
        when(host.getResourceType()).thenReturn(ResourceType.HOST);
        when(resources.findById("resource")).thenReturn(Optional.of(host));
        assertSharedReads(catalog.preview(9L, "ip", "chat"), Scope.HOST);
        jdbc.update("""
                INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,submission_key_digest,
                    request_digest,status,request_snapshot_json) VALUES('MANUAL',9,'chat',?,?,'FAILED','{}')
                """, "b".repeat(64), "c".repeat(64));
        assertSharedReads(catalog.preview(9L, "ip", "chat"), Scope.INVESTIGATION);
        session.setId("ops_config_1");
        when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
        assertEquals(Scope.HOST, catalog.preview(9L, "ip", session.getId()).scope());
        session.setId("opaque");
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)
                VALUES('opaque',1,1,9,'PENDING')
                """);
        when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
        when(turns.current(session.getId())).thenReturn(new ChatTurnService.Turn("ops", session.getId(), 9L,
                "COMPLETED", null, null, null, null, null, null, null));
        when(turns.attempts("ops")).thenReturn(List.of(new ChatTurnService.Attempt("r2", "ops", session.getId(),
                1, "COMPLETED", null, null, null, null)));
        when(runs.deliverySettings(session.getId(), "r2")).thenReturn(settings("BUILD", true, null));
        assertSharedReads(catalog.preview(9L, "ip", session.getId()), Scope.OPERATIONS);
        verifyNoInteractions(engine, mcp);
    }

    private static void assertSharedReads(CapabilityCatalog.Preview result, Scope scope) {
        assertEquals(scope, result.scope());
        assertEquals(List.of(new Group("SITE", Effect.READ, State.EXPECTED, null),
                        new Group("KNOWLEDGE", Effect.READ, State.EXPECTED, null)),
                result.groups().stream().filter(g -> g.state() == State.EXPECTED).toList());
    }

    @Test
    void missingModelAndUnknownModeStayConditional() {
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("OTHER", true, null));
        assertConditional(Reason.SETTINGS);
        when(connections.resolveRuntime(any(), any())).thenReturn(null);
        when(runs.deliverySettings("chat", "r1")).thenReturn(settings("BUILD", true, null));
        assertConditional(Reason.MODEL);
        verifyNoInteractions(engine, mcp);
    }

    @Test
    void unreviewedMethodsOnReadOnlySourcesFailCatalogConsistency() {
        for (Topic topic : Topic.values()) {
            if (topic.readOrigin != null) assertFalse(topic.readNames().isEmpty(), topic.name());
        }
        for (var topic : List.of(Topic.HOSTS, Topic.MONITORING, Topic.AUDIT, Topic.KNOWLEDGE)) {
            for (var method : topic.source.getDeclaredMethods()) {
                var tool = method.getAnnotation(Tool.class);
                if (tool == null) continue;
                String name = tool.name().isBlank() ? method.getName() : tool.name();
                assertTrue(topic.readNames().contains(name), "Unregistered native read: " + name);
            }
        }
    }

    private void assertConditional(Reason reason) {
        var groups = catalog.preview(9L, "ip", "chat").groups();
        assertFalse(groups.isEmpty());
        assertTrue(groups.stream().allMatch(g -> g.state() == State.CONDITIONAL && g.reason() == reason));
    }

    private AiChatRuns.DeliverySettings settings(String mode, boolean tools, List<String> targets) {
        return new AiChatRuns.DeliverySettings(null, null, targets, mode, "expert", tools);
    }
}
