package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.evidence.IncidentReviews;
import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.extension.McpRemoteClient;
import com.easyshell.server.ai.extension.SkillChatTool;
import com.easyshell.server.ai.extension.SkillReferences;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.knowledge.external.ConnectorService;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.ops.AiOpsIncidentContext;
import com.easyshell.server.ai.ops.AiOpsSessionTools;
import com.easyshell.server.ai.ops.AiOpsToolCatalog;
import com.easyshell.server.ai.orchestrator.RequestEvidence.*;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceScope.HostTarget;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.service.McpAutoApprovalPreference;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.workflow.code.CodeExecutionBackend;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.easyshell.server.ai.context.ChatExecutionMode.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RequestAudienceTest {
    private static final HostTarget HOST = new HostTarget("host", 3);
    private static final String ENDPOINT = "https://example.test/mcp";
    private final AiChatSession session = new AiChatSession();
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final HostAclService hosts = mock(HostAclService.class);
    private final ConnectorService connectors = mock(ConnectorService.class);
    private final McpRemoteClient remote = mock(McpRemoteClient.class);
    private final IncidentReviews reviews = mock(IncidentReviews.class);
    private final AiOpsSessionTools ops = mock(AiOpsSessionTools.class);
    private final AiOpsIncidentContext incidents = mock(AiOpsIncidentContext.class);
    private JdbcTemplate db;
    private ExtensionService extensions;
    private McpChatTools mcp;
    private final SkillScriptTools scripts = mock(SkillScriptTools.class);
    private RequestAudience access;

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source);
        db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'operator','unused','USER',1)");
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('s',7,'fixture',0)");
        session.setId("s");
        session.setUserId(7L);
        var sessions = mock(AiChatSessionRepository.class);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        extensions = new ExtensionService(db, users, new ObjectMapper(), null, remote,
                new DataSourceTransactionManager(source), ENDPOINT + "|lookup|digest");
        ReflectionTestUtils.setField(extensions, "mcpAutoApproval", new McpAutoApprovalPreference(db, users, null));
        mcp = new McpChatTools(extensions, null, null);
        access = new RequestAudience(db, new AiSessionAccess(sessions, users), resources,
                new AiOpsToolCatalog(incidents, ops, null, null), reviews, hosts, connectors, extensions, mcp, scripts, new RequestAttemptStore(db));
    }

    private Audience current() {
        return new Audience(false, ChatSessionLinks.read(db, "s"), List.of(), List.of(), null, null, null, null, null, null);
    }

    private Snapshot snapshot(Audience audience) {
        return snapshot(audience, BUILD, List.of());
    }

    private Snapshot snapshot(Audience audience, ChatExecutionMode mode, List<Definition> tools) {
        return new Snapshot(1, mode, audience, List.of(), null, List.of(), false, null, null, 0, null, tools);
    }

    private void read(Snapshot snapshot) { access.requireCurrent("s", 7, "ip", snapshot); }

    private void denied(Snapshot snapshot) {
        assertThatThrownBy(() -> read(snapshot)).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getCode()).isEqualTo(403);
            assertThat(failure.getErrorCode()).isEqualTo("CHAT_REQUEST_UNAVAILABLE");
            assertThat(failure).hasNoCause();
        });
    }

    @Test
    void sharedHistoryStillRequiresAnActiveActorAndAnOriginalNonDelegatedSession() {
        db.update("UPDATE ai_chat_session SET user_id=9 WHERE id='s'");
        session.setUserId(9L);
        var original = snapshot(current());
        read(original);
        denied(snapshot(new Audience(true, ChatSessionLinks.NONE, List.of(), List.of(), null, null, null, null, null, null)));
        session.setParentSessionId("parent");
        denied(original);
        session.setParentSessionId(null);
        when(users.requireActive(7L)).thenThrow(new BusinessException(401, "private reason"));
        denied(original);
    }

    @Test
    void workspaceSubsetRequiresBothTheMembershipRevisionAndEverySelectedGeneration() {
        session.setWorkspaceClusterId(8L);
        var snapshot = snapshot(new Audience(false, ChatSessionLinks.NONE, List.of(new Resource("agent", "CLUSTER", "8", 0, 4)),
                List.of(HOST), null, null, null, null, null, null));
        when(resources.resolveCurrentReadScopeInCurrentTransaction("agent", 7L, "ip")).thenReturn(
                new ResourceScope("agent", ResourceType.CLUSTER, "8", 0, 7L, "ip", List.of(HOST, new HostTarget("other", 1)), 4),
                new ResourceScope("agent", ResourceType.CLUSTER, "8", 0, 7L, "ip", List.of(HOST), 5),
                new ResourceScope("agent", ResourceType.CLUSTER, "8", 0, 7L, "ip", List.of(new HostTarget("host", 4)), 4));
        read(snapshot);
        denied(snapshot);
        denied(snapshot);
        denied(snapshot(current()));
    }

    @Test
    void hostSelectionAndDirectConversationRequireTheirOwnCurrentProofs() {
        var proof = new ResourceScope("agent", ResourceType.HOST, "host", 3, 7L, "ip", List.of(HOST));
        var snapshot = snapshot(new Audience(false, ChatSessionLinks.NONE, List.of(new Resource("agent", "HOST", "host", 3, 0)),
                List.of(HOST), null, null, null, null, null, null));
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(proof)))
                .thenReturn(List.of(proof)).thenReturn(List.of());
        read(snapshot);
        denied(snapshot);
        session.setResourceAgentId("agent");
        denied(snapshot);
        when(resources.requireConversationScopeInCurrentTransaction(proof)).thenReturn(proof);
        read(snapshot);
    }

    @Test
    void lookupRequiresTheCurrentConnectorRevisionAndExactEnabledKnowledgeBase() {
        db.update("INSERT INTO ai_knowledge_base(id,scope,name,enabled) VALUES('kb_a','SYSTEM','manual',TRUE)");
        var snapshot = snapshot(new Audience(false, ChatSessionLinks.NONE, List.of(), List.of(), "source:3", "kb_a",
                null, null, null, null));
        denied(snapshot);
        when(connectors.current(7, "source:3")).thenReturn(true);
        read(snapshot);
        db.update("UPDATE ai_knowledge_base SET enabled=FALSE WHERE id='kb_a'");
        denied(snapshot);
        verifyNoMoreInteractions(remote);
    }

    @Test
    void manualSkillOfferDependsOnlyOnTheSelectedRevisionAndNotAutomaticDiscovery() {
        db.update("INSERT INTO ai_extension(id,kind,name,enabled,approval_mode,created_by) VALUES('manual','SKILL','doc',TRUE,'EACH_CALL',7)");
        db.update("""
                INSERT INTO ai_extension_revision(extension_id,revision,content_digest,definition_json,created_by)
                VALUES('manual',1,'digest','{}',7)
                """);
        var context = new AiToolContext(7L, "ip", "s", new AiToolContext.Global());
        var registry = new CapabilityRegistry(BUILD, CapabilityRegistry.ScopeKind.RETRIEVAL);
        registry.register(Origin.DOCUMENT_SKILL, SkillChatTool.selected(extensions, context,
                SkillReferences.Selection.bind(extensions, context, "manual", null), new SkillReferences()));
        var offered = definitions(registry);
        assertThat(offered).hasSize(1);
        var selected = snapshot(new Audience(false, ChatSessionLinks.NONE, List.of(), List.of(), null, null,
                null, "manual", null, 1L), BUILD, offered);
        read(selected);
        denied(snapshot(current(), BUILD, offered));
        db.update("UPDATE ai_extension SET enabled=FALSE WHERE id='manual'");
        denied(selected);
        verifyNoInteractions(scripts);
    }

    @Test
    void scriptOfferRequiresTheSameAutomaticCatalogAndCurrentRuntimeContract() {
        db.update("INSERT INTO ai_extension(id,kind,name,enabled,approval_mode,created_by) VALUES('skill','SKILL','doc',TRUE,'AUTO',7)");
        db.update("""
                INSERT INTO ai_extension_revision(extension_id,revision,content_digest,definition_json,created_by)
                VALUES('skill',1,'digest','{}',7)
                """);
        var context = new AiToolContext(7L, "ip", "s", new AiToolContext.Global());
        var catalog = extensions.publishedSkills(7L, "s");
        var worker = mock(CodeExecutionBackend.class);
        when(worker.isAvailable()).thenReturn(true);
        var script = new SkillScriptTools(extensions, null, null, worker).callback(context, catalog);
        when(scripts.callback(context, catalog)).thenReturn(script);
        var registry = new CapabilityRegistry(BUILD, CapabilityRegistry.ScopeKind.GLOBAL, true);
        registry.register(Origin.SKILL_SCRIPT, script);
        var offered = definitions(registry);
        assertThat(offered).hasSize(1);
        var snapshot = snapshot(current(), BUILD, offered);
        read(snapshot);
        denied(snapshot(current(), PLAN, offered));
        denied(snapshot(new Audience(false, ChatSessionLinks.NONE, List.of(), List.of(), null, null,
                null, "skill", null, 1L), BUILD, offered));
        db.update("UPDATE ai_extension SET approval_mode='EACH_CALL' WHERE id='skill'");
        denied(snapshot);
        verify(worker, only()).isAvailable();
    }

    @Test
    void selectedSkillAndAutomaticCatalogCannotAdoptNewRevisions() {
        db.update("INSERT INTO ai_extension(id,kind,name,enabled,approval_mode,created_by) VALUES('skill','SKILL','doc',TRUE,'AUTO',7)");
        db.update("""
                INSERT INTO ai_extension_revision(extension_id,revision,content_digest,definition_json,created_by)
                VALUES('skill',1,'digest','{}',7),('skill',2,'next','{}',7)
                """);
        var selected = snapshot(new Audience(false, ChatSessionLinks.NONE, List.of(), List.of(), null, null,
                null, "skill", null, 1L));
        var registry = new CapabilityRegistry(PLAN, CapabilityRegistry.ScopeKind.GLOBAL, true);
        registry.register(Origin.DOCUMENT_SKILL, new SkillChatTool(extensions,
                new AiToolContext(7L, "ip", "s", new AiToolContext.Global(), PLAN), extensions.publishedSkills(7L, "s")));
        var automatic = snapshot(current(), PLAN, definitions(registry));
        read(selected);
        read(automatic);
        db.update("UPDATE ai_extension SET revision=2 WHERE id='skill'");
        denied(selected);
        denied(automatic);
    }

    private List<Definition> definitions(CapabilityRegistry registry) {
        return registry.entries().stream().map(entry -> new Definition(entry.identity(), entry.connectionId(), null, null,
                InstructionSet.Visibility.WITHHELD)).toList();
    }

    @ParameterizedTest
    @EnumSource(ChatExecutionMode.class)
    void everyOfferedConnectionRequiresTheExactLocalGrantEvenBehindDenialWrappers(ChatExecutionMode mode) {
        when(remote.permitsLookup(ENDPOINT, "lookup", Map.of())).thenReturn(true);
        for (String id : List.of("first", "second")) {
            db.update("INSERT INTO ai_extension(id,kind,name,source_url,enabled,created_by) VALUES(?,'MCP',?,?,TRUE,7)", id, id, ENDPOINT);
            db.update("""
                    INSERT INTO ai_mcp_tool_grant(extension_id,tool_name,definition_digest,description,input_schema,enabled)
                    VALUES(?,'lookup','digest','fixture','{"type":"object"}',TRUE)
                    """, id);
        }
        var registry = new CapabilityRegistry(mode, CapabilityRegistry.ScopeKind.GLOBAL, true);
        registry.register(Origin.MCP, mcp.catalog(new AiToolContext(7L, "ip", "s", new AiToolContext.Global(), mode), null));
        assertThat(registry.entries()).hasSize(2).allMatch(entry -> entry.callback() instanceof CapabilityRegistry.Denial);
        var offered = definitions(registry);
        var snapshot = snapshot(current(), mode, offered);
        read(snapshot);
        var wrongConnection = new Definition(offered.get(1).identity(), offered.get(0).connectionId(),
                null, null, InstructionSet.Visibility.WITHHELD);
        denied(snapshot(current(), mode, List.of(wrongConnection)));
        db.update("UPDATE ai_extension SET revision=2 WHERE id='second'");
        denied(snapshot);
        db.update("UPDATE ai_mcp_tool_grant SET enabled=FALSE WHERE extension_id='second'");
        denied(snapshot(new Audience(false, ChatSessionLinks.NONE, List.of(), List.of(), null, null, "second", null, null, null)));
        verify(remote, atLeastOnce()).permitsLookup(ENDPOINT, "lookup", Map.of());
        verifyNoMoreInteractions(remote);
    }

    @Test
    void detachedReviewRequiresCurrentVisibilityAndCannotChangeItsLink() {
        session.setReviewIncidentRef("ops:1");
        db.update("UPDATE ai_chat_session SET review_incident_ref='ops:1' WHERE id='s'");
        var review = snapshot(current(), PLAN, List.of());
        read(review);
        doThrow(new BusinessException(404, "private")).when(reviews).revalidate(session, 7L, "ops:1", true);
        denied(review);
        db.update("UPDATE ai_chat_session SET review_incident_ref='ops:2' WHERE id='s'");
        denied(review);
        verify(reviews, times(2)).revalidate(session, 7L, "ops:1", true);
    }

    @Test
    void operationsNeedCurrentAdmissionAndAnActiveMatchingIncident() {
        db.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,run_id,status,trigger_kind)
                VALUES('s',1,1,2,7,'run','COMPLETED','INCIDENT')
                """);
        var snapshot = snapshot(current());
        var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name("readOpsIncident")
                .description("fixture").inputSchema("{}").build());
        when(ops.catalog(any())).thenReturn(new ToolCallback[]{callback}).thenReturn(new ToolCallback[0]);
        denied(snapshot);
        when(incidents.findBySession("s")).thenReturn(Optional.of(new AiOpsIncidentContext.Context(
                2, 1, 7, "host", 3L, true, "s", null, null)));
        read(snapshot);
        denied(snapshot);
    }

    @Test
    void scanTargetsRemainGenerationBoundAfterSettlement() {
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,submission_key_digest,
                    request_digest,status,request_snapshot_json) VALUES(1,'MANUAL',7,'s','submission','request','COMPLETED','{}')
                """);
        db.update("INSERT INTO host_security_scan_target(scan_id,agent_id,generation) VALUES(1,'host',3)");
        var snapshot = snapshot(current());
        when(hosts.matchesGenerations(7, Map.of("host", 3L))).thenReturn(true, false);
        read(snapshot);
        denied(snapshot);
    }

    @Test
    void generationRequiresTheOriginalFindingAndLiveHost() {
        db.update("""
                INSERT INTO host_security_finding(id,fingerprint,agent_id,generation,severity,type,confidence,
                        title,first_seen_at,last_seen_at,created_by)
                VALUES(1,'fingerprint','host',3,'HIGH','EXPOSURE','LIKELY','fixture',NOW(),NOW(),7)
                """);
        db.update("""
                INSERT INTO host_security_script_generation(session_id,actor_id,finding_id,agent_id,generation,kind,first_run_id)
                VALUES('s',7,1,'host',3,'VERIFY','run')
                """);
        var snapshot = snapshot(current());
        denied(snapshot);
        when(hosts.isActiveGeneration(7L, "host", 3)).thenReturn(true);
        read(snapshot);
        db.update("UPDATE host_security_finding SET generation=4 WHERE id=1");
        denied(snapshot);
    }
}
