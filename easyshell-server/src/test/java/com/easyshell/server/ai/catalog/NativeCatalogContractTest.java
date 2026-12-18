package com.easyshell.server.ai.catalog;

import com.easyshell.server.ai.action.BusinessFormTools;
import com.easyshell.server.ai.activity.SiteQuery;
import com.easyshell.server.ai.activity.SiteRecordReader;
import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.knowledge.KnowledgeBaseSeeder;
import com.easyshell.server.ai.knowledge.KnowledgeBaseService;
import com.easyshell.server.ai.knowledge.external.ConnectorTransport;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ScopedToolAccess;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static com.easyshell.server.ai.context.ChatExecutionMode.BUILD;
import static com.easyshell.server.ai.context.ChatExecutionMode.PLAN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Exercise the installed factories and the shipped guide without invoking any callback. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class NativeCatalogContractTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
    }

    @TestBean DispatchConfirmationHmac dispatchConfirmationHmac;
    static DispatchConfirmationHmac dispatchConfirmationHmac() {
        return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
    }

    @MockitoBean StringRedisTemplate redis;
    @MockitoBean ChatModelFactory models;
    @MockitoBean ScopedToolAccess access;
    @MockitoBean HumanTurnProof proofs;
    @MockitoBean ConnectorTransport transport;
    @Autowired NativeGroups groups;
    @Autowired KnowledgeBaseService knowledge;
    @Autowired OrchestratorEngine engine;
    @Autowired BusinessFormTools forms;
    @Autowired AssistantTools assistant;
    @Autowired SiteRecords site;
    private Long actor;
    private AiToolContext.Hosts selected;

    @BeforeEach
    void session(@Autowired UserRepository users, @Autowired AiChatSessionRepository sessions) {
        var user = new User();
        user.setUsername("catalog-reader");
        user.setPassword("{noop}unused");
        user.setRole("super_admin");
        user.setStatus(1);
        actor = users.saveAndFlush(user).getId();
        var session = new AiChatSession();
        session.setId("catalog");
        session.setTitle("Catalog");
        session.setUserId(actor);
        sessions.saveAndFlush(session);
        var proof = new ResourceScope("resource", ResourceType.HOST, "host", 1, actor, "ip",
                List.of(new ResourceScope.HostTarget("host", 1)));
        selected = new AiToolContext.Hosts(new HostSelection(List.of(proof)));
    }

    @Test
    void installedDomainsMatchTheManualAndProviderDescriptionByTimeBasis() {
        var domains = site.domains(actor);
        // New readers and changes from historical records to snapshots both need review.
        var reviewed = Map.of(
                SiteQuery.Basis.CURRENT, Set.of("OPS_PLAN", "OPS_RULE", "MONITOR_PROBE", "MONITOR_TRIGGER",
                        "SCHEDULE", "HOST", "SOFTWARE", "CLUSTER", "SCRIPT", "MODEL", "EXTENSION"),
                SiteQuery.Basis.STARTED_IN_PERIOD, Set.of("OPS_INCIDENT", "OPS_NOTICE", "MONITOR_RUN",
                        "MONITOR_METRIC", "MONITOR_DELIVERY", "SECURITY_SCAN", "SECURITY_FINDING", "SECURITY_REPORT",
                        "TASK", "JOB", "APPROVAL", "WORKFLOW_RUN", "SCHEDULE_OCCURRENCE", "INSPECT_REPORT",
                        "SOFTWARE_CHANGE", "CLUSTER_CHANGE", "CHAT_TURN", "AUDIT", "MODEL_USAGE"),
                SiteQuery.Basis.ACTIVITY_IN_PERIOD, Set.of("OPS_INCIDENT"),
                SiteQuery.Basis.AFFECTED_IN_PERIOD, Set.of("OPS_INCIDENT"));
        var bases = reviewed.keySet().stream().map(SiteQuery.Basis::name).toList();
        assertThat(domains).allSatisfy(d -> assertThat(d.bases()).isNotEmpty().isSubsetOf(bases));
        var manual = knowledge.readEntry(actor, KnowledgeBaseSeeder.SYSTEM_BASE_ID, "kbe_system_overview").content();
        for (var basis : SiteQuery.Basis.values()) {
            var names = domains.stream().filter(d -> d.bases().contains(basis.name()))
                    .map(SiteRecordReader.Domain::domain).sorted().toList();
            assertThat(names).as(basis.name()).containsExactlyInAnyOrderElementsOf(reviewed.get(basis));
            assertThat(manual).contains("\n- " + basis + ": " + String.join(", ", names) + "\n");
        }
        var snapshot = primary(request(selected, PLAN)).freeze();
        var description = snapshot.dispatch().get("searchSiteRecords").getToolDefinition().description();
        var labels = domains.stream().map(d -> d.domain() + (d.bases().equals(List.of("CURRENT"))
                ? " (CURRENT only)" : "")).sorted().toList();
        assertThat(description).endsWith(" Domains: " + String.join(", ", labels) + ".");
        verifyNoInteractions(transport, proofs);
    }

    @Test
    void shippedToolReferencesAndReviewedExceptionsCoverTheActualPrimaryRegistries() {
        var global = primary(request(new AiToolContext.Global(), BUILD)).names();
        var host = primary(request(selected, BUILD)).names();
        assertThat(groups.registrations()).extracting(NativeGroups.Registration::topic)
                .containsExactly(NativeGroups.Topic.values());
        var plan = new AiToolContext(actor, "ip", "catalog", new AiToolContext.Global(), PLAN);
        var preview = Arrays.stream(engine.executionCallbacks(plan, false, "expert"))
                .map(callback -> callback.getToolDefinition().name()).toList();

        var scan = request(selected, BUILD);
        scan.setUserMessage("Keep an eye on this machine and look for unusual logins");
        when(proofs.offerDraft(scan)).thenReturn(new HumanTurnProof.Proof(actor, "catalog", "turn", "run",
                "submission", 1L, scan.getUserMessage()));
        var action = new CapabilityRegistry(BUILD, CapabilityRegistry.ScopeKind.BOUND);
        forms.register(action, scan);
        assertThat(action.entries()).extracting(CapabilityRegistry.Entry::name)
                .containsExactlyInAnyOrder("prepareOpsPlan", "openManualOpsPlan", "prepareSecurityInvestigation");
        assertThat(action.entries()).allSatisfy(entry -> {
            assertThat(entry.origin()).isEqualTo(Origin.BUSINESS_FORM);
            assertThat(entry.identity().effect()).isEqualTo(CapabilityRegistry.Effect.PREPARE);
            assertThat(global).doesNotContain(entry.name());
            assertThat(host).doesNotContain(entry.name());
        });
        var readOnly = new CapabilityRegistry(PLAN, CapabilityRegistry.ScopeKind.GLOBAL);
        forms.register(readOnly, request(new AiToolContext.Global(), PLAN));
        assertThat(readOnly.entries()).isEmpty();

        var registered = new TreeSet<>(global);
        registered.addAll(host);
        action.entries().forEach(entry -> registered.add(entry.name()));
        assertThat(registered).doesNotContain("startSecurityInvestigation", "createOpsPlan");
        var references = new TreeSet<String>();
        var tool = Pattern.compile("`([a-z][A-Za-z0-9_]*)`");
        for (var entry : knowledge.listEntries(actor, KnowledgeBaseSeeder.SYSTEM_BASE_ID)) {
            tool.matcher(entry.content()).results().forEach(match -> references.add(match.group(1)));
        }
        for (var group : groups.registrations()) {
            if (group.names().isEmpty()) continue;
            assertThat(preview).as("Plan preview: %s", group.topic()).containsAll(group.names());
            assertThat(global).as("Build registration: %s", group.topic()).containsAll(group.names());
            assertThat(references).as("Guide: %s", group.topic()).containsAll(group.names());
        }
        // The guide is task-oriented. Keep reviewed helpers outside its examples test-only.
        var helpers = Set.of("requestAddHostTag", "requestRemoveHostTag", "takeoverHost", "detectSoftware",
                "listScripts", "getScriptDetail", "requestCreateScript", "triggerScheduledTask", "saveSecurityFindingScript",
                "listProjectKnowledge", "saveProjectNote", "saveProjectPlan",
                "saveProjectTodo", "updateProjectTodo", "readSessionTodos", "writeSessionTodos", "askUser",
                "delegateTask", "getCurrentTime", "parseTime", "timeDiff", "calculate", "convertStorageUnit",
                "extractByRegex", "diffText", "textStats", "convertFormat", "prettyPrintJson", "extractJsonPath",
                "base64", "urlEncode", "hash", "fetchUrl", "webSearch", "sendNotification", "listChannels");
        references.addAll(helpers);
        assertThat(registered).containsExactlyInAnyOrderElementsOf(references);
        verifyNoInteractions(transport);
    }

    @Test
    void reviewAndSelectedExternalSourceHaveTheSameReadNamesButDifferentEffects() {
        var review = request(selected, PLAN);
        review.setReviewOnly(true);
        var local = primary(review).freeze();
        assertThat(local.names()).containsExactlyInAnyOrder("searchSiteRecords", "readSiteRecord",
                "searchKnowledge", "readKnowledgeBlock", "toolCatalog", "manageTools");
        assertThat(local.identities()).allMatch(i -> i.effect() == CapabilityRegistry.Effect.READ
                || i.effect() == CapabilityRegistry.Effect.DISCOVER);

        var lookup = request(selected, BUILD);
        lookup.setConnectorId("a".repeat(32) + ":1");
        lookup.setRetrievalOnly(true);
        lookup.setUserMessage("Search the manual for gateway 502");
        var remote = primary(lookup).freeze();
        assertThat(remote.names()).containsExactlyInAnyOrderElementsOf(local.names());
        assertThat(remote.identities()).filteredOn(i -> i.effect() == CapabilityRegistry.Effect.OUTBOUND)
                .extracting(CapabilityRegistry.Identity::capabilityKey)
                .containsExactlyInAnyOrder("searchKnowledge", "readKnowledgeBlock");
        verifyNoInteractions(proofs, transport);
        assertThat(remote.dispatch().get("searchKnowledge").call("{\"query\":\"gateway 502\"}"))
                .contains("EXTERNAL_NOT_APPROVED");
        verify(proofs).require(lookup);
        verifyNoInteractions(transport);
    }

    private OrchestratorRequest request(AiToolContext.Scope scope, ChatExecutionMode mode) {
        var run = new OrchestrationRun("run");
        run.bindSession("catalog", event -> {});
        run.bindExecutionMode(mode);
        var request = new OrchestratorRequest();
        request.setRun(run);
        request.setUserId(actor);
        request.setSessionId(run.sessionId());
        request.setUserMessage("Hello");
        request.setExecutionMode(mode);
        request.setToolContext(new AiToolContext(actor, "ip", run.sessionId(), scope, mode));
        request.setSiteInteractive(true);
        request.setInteractiveChat(scope instanceof AiToolContext.Global);
        request.setInteractiveHostInventory(scope instanceof AiToolContext.Hosts);
        return request;
    }

    private TurnToolContext primary(OrchestratorRequest request) {
        // Stop at the production registration boundary, before any provider request or dispatch.
        var prepared = assistant.prepare(request);
        CapabilityRegistry registry = ReflectionTestUtils.invokeMethod(engine, "resolvedPrimaryRegistry", request);
        return ReflectionTestUtils.invokeMethod(engine, "primaryTools", request, registry, prepared);
    }
}
