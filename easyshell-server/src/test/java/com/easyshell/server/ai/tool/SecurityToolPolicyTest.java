package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ScopedOperationCallbacks;
import com.easyshell.server.ai.tool.scope.ScopedReadToolFactory;
import com.easyshell.server.ai.tool.scope.ScopedToolAccess;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.InvestigationRef;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@DisplayName("H-1 security tool policy — top-level reads, scan-bound writes, no delegated child tools")
class SecurityToolPolicyTest {

    private final HostSecurityFindingService findingService = mock(HostSecurityFindingService.class);
    private final HostSecurityQueryService queryService = mock(HostSecurityQueryService.class);
    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityFindingRepository findingRepository = mock(HostSecurityFindingRepository.class);
    private final HostSecurityObservationRepository observations = mock(HostSecurityObservationRepository.class);
    private final HostSecurityStateEventRepository stateEvents = mock(HostSecurityStateEventRepository.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);

    private final HostSecurityFindingTool securityTool = new HostSecurityFindingTool(findingService, queryService,
            scans, findingRepository, observations, stateEvents, sessions, users,
            new SensitiveDataFilter(), new ObjectMapper());

    private final AiToolContext global = new AiToolContext(7L, "ip", "session-1",
            new AiToolContext.Global());
    private final AiToolContext child = new AiToolContext(7L, "ip", "child-1",
            new AiToolContext.Global());
    private final HostSecurityScan scan = scan();
    private final ChatSessionLinks investigation = ChatSessionLinks.forScan(
            new InvestigationRef(11, 7, HostSecurityScanType.MANUAL, null, null));

    @BeforeEach
    void setup() {
        when(sessions.findById("session-1")).thenReturn(Optional.of(session("session-1", null)));
        when(sessions.findById("child-1")).thenReturn(Optional.of(session("child-1", "session-1")));
        when(scans.sessionBindings("session-1")).thenReturn(List.of());
    }

    @Test
    @DisplayName("PLAN keeps security reads but never the finding write")
    void planPolicyIsReadOnly() {
        ToolCallback readList = callback("listSecurityFindings");
        ToolCallback readDetail = callback("getSecurityFinding");
        ToolCallback write = callback("createOrUpdateSecurityFinding");

        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.SECURITY_READ,
                new ToolCallback[]{readList, readDetail})).containsExactly(readList, readDetail);
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.SECURITY_WRITE,
                new ToolCallback[]{write})).isEmpty();
        assertThat(PlanToolPolicy.register(ChatExecutionMode.PLAN, PlanToolPolicy.Origin.SECURITY_READ,
                new ToolCallback[]{readList, readDetail, write}))
                .containsExactly(readList, readDetail);
    }

    @Test
    @DisplayName("top-level session reads without a scan; write appears only with an active scan")
    void topLevelReadsAndScanBoundWrites() {
        assertThat(names(securityTool.readCallbacks(global)))
                .containsExactlyInAnyOrder("listSecurityFindings", "getSecurityFinding");
        assertThat(securityTool.writeCallbacks(global)).isEmpty();

        when(scans.sessionBindings("session-1")).thenReturn(List.of(scan));
        assertThat(securityTool.writeCallbacks(global)).isEmpty();
        assertThat(names(securityTool.writeCallbacks(global.withLinks(investigation))))
                .containsExactlyInAnyOrder("createOrUpdateSecurityFinding", "summarizeSecurityInvestigation", "getInvestigationSummary");
    }

    @Test
    void manualInvestigationSummaryRemainsReadableAcrossModesWithoutGrantingPlanWrites() {
        when(scans.sessionBindings("session-1")).thenReturn(List.of(scan));
        var definitions = new java.util.ArrayList<List<com.easyshell.server.ai.capability.CapabilityRegistry.Identity>>();
        for (var mode : ChatExecutionMode.values()) {
            var actor = global.withLinks(investigation).withExecutionMode(mode);
            var catalog = new com.easyshell.server.ai.capability.CapabilityRegistry(mode,
                    com.easyshell.server.ai.capability.CapabilityRegistry.ScopeKind.BOUND, true);
            securityTool.registerCatalog(catalog, actor);
            definitions.add(catalog.entries().stream().map(com.easyshell.server.ai.capability.CapabilityRegistry.Entry::identity).toList());
            assertThat(catalog.entries()).extracting(entry -> entry.name()).containsExactlyInAnyOrder(
                    "getInvestigationSummary", "summarizeSecurityInvestigation", "createOrUpdateSecurityFinding");
            if (mode == ChatExecutionMode.PLAN) for (var entry : catalog.entries()) {
                if (entry.name().equals("getInvestigationSummary")) assertThat(entry.minimumMode()).isEqualTo(mode);
                else assertThat(entry.callback().call("{}")).contains("MODE_REQUIRED", "\"executed\":false");
            }
        }
        assertThat(definitions.get(0)).isEqualTo(definitions.get(1));
        verifyNoInteractions(findingService);
    }

    @Test
    @DisplayName("delegated child never gets security callbacks even when the parent scan is active")
    void childNeverGetsSecurityTools() {
        when(scans.sessionBindings("session-1")).thenReturn(List.of(scan));
        when(scans.sessionBindings("child-1")).thenReturn(List.of(scan));

        assertThat(securityTool.readCallbacks(child)).isEmpty();
        assertThat(securityTool.writeCallbacks(child.withLinks(investigation))).isEmpty();
    }

    @Test
    @DisplayName("bound Hosts execution registers task reads and security tools but no global tools")
    void boundHostsExecutionUsesOnlyScopedTools() throws Exception {
        when(scans.sessionBindings("session-1")).thenReturn(List.of(scan));
        var bound = new AiToolContext(7L, "ip", "session-1",
                new AiToolContext.Hosts(new HostSelection(List.of(hostProof())))).withLinks(investigation);
        var engine = engine();
        var reads = mock(ScopedReadToolFactory.class);
        var operations = mock(ScopedOperationCallbacks.class);
        engine.setScopedReadTools(reads);
        engine.setWorkspaceOperations(operations);
        ToolCallback listHosts = callback("listHosts");
        ToolCallback dashboard = callback("getDashboardStats");
        ToolCallback taskStatus = callback("getTaskStatus");
        ToolCallback taskOutput = callback("getTaskOutput");
        when(reads.createBound(bound)).thenReturn(new ToolCallback[]{listHosts, dashboard});
        when(operations.callbacks(bound)).thenReturn(new ToolCallback[]{taskStatus, taskOutput});

        Set<String> names = names(engine.executionCallbacks(bound, true));

        assertThat(names).contains("listSecurityFindings", "getSecurityFinding",
                "createOrUpdateSecurityFinding", "getTaskStatus", "getTaskOutput");
        assertThat(names).doesNotContain("notification", "triggerScheduledTask", "listScheduledTasks",
                "requestAddClusterMembers", "executeScript", "createTask");
    }

    @Test
    @DisplayName("top-level engine exposes reads without a scan and adds the write only after binding")
    void engineTracksActiveScanRegistration() throws Exception {
        var engine = engine();
        Set<String> before = names(engine.executionCallbacks(global, false));
        assertThat(before).contains("listSecurityFindings", "getSecurityFinding")
                .doesNotContain("createOrUpdateSecurityFinding");

        when(scans.sessionBindings("session-1")).thenReturn(List.of(scan));
        Set<String> after = names(engine.executionCallbacks(global.withLinks(investigation), false));
        assertThat(after).contains("listSecurityFindings", "getSecurityFinding",
                "createOrUpdateSecurityFinding");
    }

    @Test
    @DisplayName("a delegated child engine context registers neither security read nor write")
    void engineNeverRegistersSecurityForChild() throws Exception {
        when(scans.sessionBindings("session-1")).thenReturn(List.of(scan));
        var engine = engine();
        assertThat(names(engine.executionCallbacks(child, false)))
                .doesNotContain("listSecurityFindings", "getSecurityFinding",
                        "createOrUpdateSecurityFinding");
    }

    private OrchestratorEngine engine() throws Exception {
        Constructor<?> constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type, Answers.RETURNS_SELF)).toArray();
        var engine = (OrchestratorEngine) constructor.newInstance(arguments);
        engine.setHostSecurityFindingTool(securityTool);
        engine.setScopedToolAccess(mock(ScopedToolAccess.class));
        return engine;
    }

    private static ResourceScope hostProof() {
        return new ResourceScope("resource", ResourceType.HOST, "host-1", 3L, 7L, "ip",
                List.of(new ResourceScope.HostTarget("host-1", 3L)));
    }

    private static AiChatSession session(String id, String parent) {
        AiChatSession session = new AiChatSession();
        session.setId(id);
        session.setUserId(7L);
        session.setParentSessionId(parent);
        session.setTitle("session");
        return session;
    }

    private static HostSecurityScan scan() {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(11L);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setActiveSessionId("session-1");
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        return scan;
    }

    private static ToolCallback callback(String name) {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name)
                .description("test").inputSchema("{\"type\":\"object\"}").build());
        return callback;
    }

    private static Set<String> names(ToolCallback[] callbacks) {
        return Arrays.stream(callbacks).map(callback -> callback.getToolDefinition().name())
                .collect(Collectors.toSet());
    }
}
