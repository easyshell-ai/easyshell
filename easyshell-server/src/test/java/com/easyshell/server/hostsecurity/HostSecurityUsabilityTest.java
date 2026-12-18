package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.ChatLaunch;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.tool.HostSecurityFindingTool;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.hostsecurity.controller.HostSecurityController;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTargetId;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.InvestigationRef;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingCommand;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptVersionVO;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationPolicy;
import com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshotBuilder;
import com.easyshell.server.hostsecurity.report.HostSecurityReportTransactionService;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityReportRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityAccess;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingUpsertResult;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptService;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUserArgumentResolver;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import com.easyshell.server.hostsecurity.service.HostSecurityEvidence;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("Host security usability optimization — manual start/stop, #11/#12 verification, identity, AI scripts, per-severity routing")
class HostSecurityUsabilityTest {

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostSecurityFindingRepository findings = mock(HostSecurityFindingRepository.class);
    private final HostSecurityObservationRepository observations = mock(HostSecurityObservationRepository.class);
    private final HostSecurityStateEventRepository stateEvents = mock(HostSecurityStateEventRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final HostSecurityScanAdmissionWriter writer = mock(HostSecurityScanAdmissionWriter.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final AiChatSubmissionService chatSubmissions = mock(AiChatSubmissionService.class);
    private final AiChatSubmissionRepository submissionRepo = mock(AiChatSubmissionRepository.class);
    private final AiChatService chatService = mock(AiChatService.class);
    private final AiChatRuns chatRuns = mock(AiChatRuns.class);
    private final ChatNotificationService chatNotifications = mock(ChatNotificationService.class);

    private HostSecurityScanService scanService;
    private HostSecurityQueryService queryService;
    private final ActiveUser alice = new ActiveUser(7L, "alice");

    @BeforeEach
    void setup() {
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);

        scanService = new HostSecurityScanService(scans, targets, identities, writer, json, users, audit, sessions);
        scanService.setAgents(agents);
        scanService.setObservations(observations);
        scanService.setSubmissionLedger(submissionRepo);
        scanService.setChatSubmissions(chatSubmissions);
        scanService.setChatService(chatService);
        scanService.setChatRuns(chatRuns);
        scanService.setChatNotifications(chatNotifications);

        queryService = new HostSecurityQueryService(scans, targets, findings, observations, stateEvents, json);
        queryService.setAgents(agents);
        queryService.setIdentities(identities);
        queryService.setSubmissions(submissionRepo);
        queryService.setChatRuns(chatRuns);
        queryService.setSensitive(new SensitiveDataFilter());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("manual empty scan (#11/#12 style) explicitly starts once, marks RUNNING, and zero-finding completion closes cleanly with in-app feedback")
    void manualStartAndZeroFindingCompletion() {
        HostSecurityScan scan = manualScan(11L, "chat_ca531cc0d4d5476d");
        scan.setDefinitionSnapshotJson("{\"agentKey\":\"operations\",\"agentDisplayName\":\"My Operations\"}");
        scan.setRequestSnapshotJson("""
                {"schemaVersion":1,"objective":"Inspect SSH","targetAgentIds":["host-1"],
                 "provider":"connection-a","model":"selected","reasoningEffort":"high"}
                """);
        HostSecurityScanTarget target = scanTarget(11L, "host-1", 3L);
        when(scans.findById(11L)).thenReturn(Optional.of(scan));
        when(scans.lockById(11L)).thenReturn(Optional.of(scan));
        when(scans.save(any(HostSecurityScan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(scans.saveAndFlush(any(HostSecurityScan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(targets.findByScanId(11L)).thenReturn(List.of(target));
        when(identities.activeGenerations(List.of("host-1"))).thenReturn(Map.of("host-1", 3L));
        AiChatSession session = new AiChatSession();
        session.setId("chat_ca531cc0d4d5476d");
        session.setUserId(7L);
        session.setMessageCount(0);
        when(sessions.findById("chat_ca531cc0d4d5476d")).thenReturn(Optional.of(session));
        when(chatSubmissions.lookup(7L, "security-scan-start:11"))
                .thenThrow(new BusinessException(404, "Chat submission not found"));
        var launch = new ChatLaunch.Investigation(11L, 7L, session.getId(), null, null);
        when(chatSubmissions.submitInvestigation(any(), eq(launch), eq("security-scan-start:11"), any(), any()))
                .thenAnswer(invocation -> {
                    invocation.<java.util.function.BiConsumer<String, String>>getArgument(4)
                            .accept("run-11", "chat_ca531cc0d4d5476d");
                    assertThat(scan.getAiRunId()).isEqualTo("run-11");
                    assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
                    return new AiChatSubmissionService.Result("ASSOCIATED", false, "run-11",
                            "chat_ca531cc0d4d5476d", null);
                });

        // Before start: query service reports NOT_STARTED and canStart=true
        HostSecurityScanVO beforeStart = queryService.scanDetail(scan, scan.getActorUserId());
        assertThat(beforeStart.launchState()).isEqualTo(HostSecurityLaunchState.NOT_STARTED);
        assertThat(beforeStart.canStart()).isTrue();
        assertThat(beforeStart.canStop()).isFalse();

        HostSecurityScan started = scanService.start(11L, alice, "127.0.0.1");
        assertThat(started.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        assertThat(started.getAiRunId()).isEqualTo("run-11");
        assertThat(target.getState()).isEqualTo(HostSecurityScanTargetState.RUNNING);
        var request = ArgumentCaptor.forClass(com.easyshell.server.ai.model.dto.AiChatRequest.class);
        verify(chatSubmissions).submitInvestigation(request.capture(), eq(launch), eq("security-scan-start:11"), any(), any());
        assertThat(request.getValue().getAgentKey()).isEqualTo("operations");
        assertThat(request.getValue().getProvider()).isEqualTo("connection-a");
        assertThat(request.getValue().getModel()).isEqualTo("selected");
        assertThat(request.getValue().getReasoningEffort()).isEqualTo("high");

        // Zero-finding completion via closeScan
        when(observations.countDistinctFindingIdsByScanId(11L)).thenReturn(0L);
        var evidence = mock(HostSecurityEvidence.class);
        when(evidence.evidence(scan, List.of(target))).thenReturn(List.of(
                new HostSecurityEvidence.Evidence("task-1", "job-1", target.getId())));
        scanService.setScopedEvidence(evidence);
        HostSecurityScan completed = scanService.closeScan(11L, HostSecurityScanStatus.COMPLETED,
                "run-11", "chat-run:COMPLETED", "chat-event");
        assertThat(completed.getStatus()).isEqualTo(HostSecurityScanStatus.COMPLETED);
        assertThat(completed.getActiveSessionId()).isNull();
        assertThat(target.getState()).isEqualTo(HostSecurityScanTargetState.COMPLETED);
        verify(chatNotifications).securityScanLifecycle(eq(7L), eq("chat_ca531cc0d4d5476d"),
                eq(11L), contains("已完成"), contains("未登记风险"), eq("security:scan:11:completed"));
    }

    @Test
    @DisplayName("starting a scan whose target generation changed stops before submission")
    void startRejectsChangedGenerationBeforeSubmission() {
        HostSecurityScan scan = manualScan(11L, "chat_legacy");
        HostSecurityScanTarget target = scanTarget(11L, "host-1", 3L);
        when(scans.findById(11L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(11L)).thenReturn(List.of(target));
        when(identities.activeGenerations(List.of("host-1")))
                .thenReturn(Map.of("host-1", 3L)).thenReturn(Map.of("host-1", 4L));
        AiChatSession session = new AiChatSession();
        session.setId("chat_legacy");
        session.setUserId(7L);
        session.setMessageCount(0);
        when(sessions.findById("chat_legacy")).thenReturn(Optional.of(session));
        when(chatSubmissions.lookup(7L, "security-scan-start:11"))
                .thenThrow(new BusinessException(404, "not found"));

        assertThat(queryService.scanDetail(scan, alice.id()).targets().get(0).generationCurrent()).isTrue();
        assertThatThrownBy(() -> scanService.start(11L, alice, "127.0.0.1"))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getMessage()).contains("TARGET_GENERATION_CHANGED: host-1");
                });
        verify(identities, times(2)).activeGenerations(List.of("host-1"));
        verifyNoMoreInteractions(identities);
        verify(chatSubmissions, never()).submit(any(), anyLong(), anyString(), any());
        verify(chatSubmissions, never()).submitInvestigation(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("UNKNOWN submission outcome is never re-dispatched and sets launchState=UNKNOWN, canStart=false")
    void unknownSubmissionNeverRedispatches() {
        HostSecurityScan scan = manualScan(12L, "chat_918c931f7ce84782");
        when(scans.findById(12L)).thenReturn(Optional.of(scan));
        when(chatSubmissions.lookup(7L, "security-scan-start:12"))
                .thenReturn(new AiChatSubmissionService.Result("UNKNOWN", false, null, null, null));

        HostSecurityScan result = scanService.start(12L, alice, "127.0.0.1");
        assertThat(result.getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
        verify(chatSubmissions, never()).submit(any(), anyLong(), anyString(), any());
        verify(chatSubmissions, never()).submitInvestigation(any(), any(), any(), any(), any());

        when(submissionRepo.find(eq(7L), anyString()))
                .thenReturn(Optional.of(new AiChatSubmissionRepository.Entry("req", "UNKNOWN", null, null)));
        HostSecurityScanVO vo = queryService.scanDetail(scan, scan.getActorUserId());
        assertThat(vo.launchState()).isEqualTo(HostSecurityLaunchState.UNKNOWN);
        assertThat(vo.canStart()).isFalse();
    }

    @Test
    @DisplayName("starting a historical scan rejects retired or generation-changed targets fail-closed")
    void startRejectsGenerationChangedTarget() {
        HostSecurityScan scan = manualScan(11L, "chat_empty");
        HostSecurityScanTarget target = scanTarget(11L, "host-1", 3L);
        when(scans.findById(11L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(11L)).thenReturn(List.of(target));
        when(identities.activeGenerations(List.of("host-1"))).thenReturn(Map.of("host-1", 4L));
        AiChatSession session = new AiChatSession();
        session.setId("chat_empty");
        session.setUserId(7L);
        session.setMessageCount(0);
        when(sessions.findById("chat_empty")).thenReturn(Optional.of(session));
        when(chatSubmissions.lookup(7L, "security-scan-start:11"))
                .thenThrow(new BusinessException(404, "not found"));

        assertThatThrownBy(() -> scanService.start(11L, alice, "127.0.0.1"))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(409);
                    assertThat(ex.getMessage()).contains("TARGET_GENERATION_CHANGED");
                });
        verify(chatSubmissions, never()).submit(any(), anyLong(), anyString(), any());
        verify(chatSubmissions, never()).submitInvestigation(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a completed run with no assistant summary does not mark the scan completed")
    void completedRunWithoutSummaryFailsScan() {
        HostSecurityScan scan = manualScan(31L, "session-31");
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setAiRunId("run-empty");
        when(scans.lockById(31L)).thenReturn(Optional.of(scan));
        when(scans.saveAndFlush(any(HostSecurityScan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(targets.findByScanId(31L)).thenReturn(List.of());
        when(chatRuns.snapshot("run-empty")).thenReturn(new AiChatRuns.Snapshot(
                "run-empty", "session-31", "COMPLETED", 0, 0, "", false, List.of(),
                "PROCESS_LOCAL", 1L, true, List.of(), null));

        HostSecurityScan closed = scanService.closeScan(31L, HostSecurityScanStatus.COMPLETED,
                "run-empty", "chat-run:COMPLETED", "chat-event");

        assertThat(closed.getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        verify(chatNotifications).securityScanLifecycle(eq(7L), eq("session-31"), eq(31L),
                contains("未完成"), contains("执行失败"), eq("security:scan:31:failed"));
    }

    @Test
    @DisplayName("a completed run with no successful host check and no finding evidence fails the scan")
    void completedRunWithoutAnyCheckFailsScan() {
        HostSecurityScan scan = manualScan(32L, "session-32");
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setAiRunId("run-32");
        scan.setStartedAt(LocalDateTime.now().minusMinutes(1));
        when(scans.lockById(32L)).thenReturn(Optional.of(scan));
        when(scans.saveAndFlush(any(HostSecurityScan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(targets.findByScanId(32L)).thenReturn(List.of(scanTarget(32L, "host-1", 3L)));
        when(observations.countDistinctFindingIdsByScanId(32L)).thenReturn(0L);
        var evidence = mock(HostSecurityEvidence.class);
        when(evidence.evidence(eq(scan), anyList())).thenThrow(new IllegalStateException("evidence unavailable"));
        scanService.setScopedEvidence(evidence);

        HostSecurityScan closed = scanService.closeScan(32L, HostSecurityScanStatus.COMPLETED,
                "run-32", "chat-run:COMPLETED", "chat-event");

        assertThat(closed.getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        verify(chatNotifications).securityScanLifecycle(eq(7L), eq("session-32"), eq(32L),
                contains("未完成"), contains("执行失败"), eq("security:scan:32:failed"));
    }

    @Test
    void scheduledPlanningWithASummaryDoesNotClaimHostCoverage() {
        HostSecurityScan scan = manualScan(34L, "session-34");
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setDefinitionSnapshotJson("{\"requiresAiSummary\":true,\"securityPolicy\":{\"executionMode\":\"PLAN\"}}");
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setAiRunId("run-34");
        scan.setAiSummary("Read the inventory; host checks were not run.");
        when(scans.lockById(34L)).thenReturn(Optional.of(scan));
        var target = scanTarget(34L, "host-1", 3L);
        when(targets.findByScanId(34L)).thenReturn(List.of(target));

        var result = scanService.closeScan(34L, HostSecurityScanStatus.COMPLETED, "run-34", "chat-run:COMPLETED", "chat-event");

        assertThat(result.getStatus()).isEqualTo(HostSecurityScanStatus.PARTIAL);
        assertThat(result.getAiSummary()).contains("host checks were not run");
        assertThat(target.getState().name()).isEqualTo("PARTIAL");
    }

    @Test
    void unrelatedActiveRunIsNotAdoptedAsInvestigationEvidence() {
        HostSecurityScan scan = manualScan(36L, "session-36");
        when(scans.findById(36L)).thenReturn(Optional.of(scan));
        when(chatSubmissions.lookup(7L, "security-scan-start:36"))
                .thenThrow(new BusinessException(404, "not found"));
        when(chatRuns.activeRunId("session-36")).thenReturn("unrelated-run");

        assertThatThrownBy(() -> scanService.start(36L, alice, null))
                .hasMessage("SCAN_SESSION_ALREADY_HAS_ACTIVITY");
        assertThat(scan.getAiRunId()).isNull();
        verify(chatSubmissions, never()).submit(any(), any(), any(), any(), any());
        verify(chatSubmissions, never()).submitInvestigation(any(), any(), any(), any(), any());
    }

    @Test
    void associatedSubmissionWithoutPreStartBindingCannotBeAdopted() {
        HostSecurityScan scan = manualScan(37L, "session-37");
        when(scans.findById(37L)).thenReturn(Optional.of(scan));
        when(chatSubmissions.lookup(7L, "security-scan-start:37")).thenReturn(
                new AiChatSubmissionService.Result("ASSOCIATED", false, "unrelated-run", "session-37", null));

        assertThatThrownBy(() -> scanService.start(37L, alice, null)).hasMessage("SCAN_SUBMISSION_NOT_BOUND");
        verify(chatSubmissions, never()).submit(any(), any(), any(), any(), any());
        verify(chatSubmissions, never()).submitInvestigation(any(), any(), any(), any(), any());
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = HostSecurityScanStatus.class, names = {"FAILED", "CANCELLED", "PARTIAL"})
    void terminalPathsKeepCoveredTargets(HostSecurityScanStatus terminal) {
        var scan = manualScan(38L, "session-38");
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setAiRunId("run-38");
        var first = scanTarget(38L, "host-1", 3L);
        var second = scanTarget(38L, "host-2", 3L);
        when(scans.lockById(38L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(38L)).thenReturn(List.of(first, second));
        var evidence = mock(HostSecurityEvidence.class);
        when(evidence.evidence(scan, List.of(first, second))).thenReturn(List.of(
                new HostSecurityEvidence.Evidence("task-1", "job-1", first.getId())));
        scanService.setScopedEvidence(evidence);

        assertThat(scanService.closeScan(38L, terminal, "run-38", "fixture", null).getStatus()).isEqualTo(terminal);
        assertThat(first.getState()).isEqualTo(HostSecurityScanTargetState.COMPLETED);
        assertThat(second.getState()).isEqualTo(HostSecurityScanTargetState.valueOf(terminal.name()));
    }

    @Test
    @DisplayName("one successful target makes the scan PARTIAL, never COMPLETED for all targets")
    void perTargetCoveragePreventsFalseCompletion() {
        HostSecurityScan scan = manualScan(33L, "session-33");
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setAiRunId("run-33");
        scan.setStartedAt(LocalDateTime.now().minusMinutes(1));
        when(scans.lockById(33L)).thenReturn(Optional.of(scan));
        when(scans.saveAndFlush(any(HostSecurityScan.class))).thenAnswer(inv -> inv.getArgument(0));
        var first = scanTarget(33L, "host-1", 3L);
        var second = scanTarget(33L, "host-2", 3L);
        when(targets.findByScanId(33L)).thenReturn(List.of(first, second));
        when(observations.countDistinctFindingIdsByScanId(33L)).thenReturn(0L);
        var evidence = mock(HostSecurityEvidence.class);
        when(evidence.evidence(scan, List.of(first, second))).thenReturn(List.of(
                new HostSecurityEvidence.Evidence("task-1", "job-1", first.getId())));
        scanService.setScopedEvidence(evidence);

        HostSecurityScan closed = scanService.closeScan(33L, HostSecurityScanStatus.COMPLETED,
                "run-33", "chat-run:COMPLETED", "chat-event");

        assertThat(closed.getStatus()).isEqualTo(HostSecurityScanStatus.PARTIAL);
        assertThat(first.getState()).isEqualTo(HostSecurityScanTargetState.COMPLETED);
        assertThat(second.getState()).isEqualTo(HostSecurityScanTargetState.PARTIAL);
    }

    @Test
    void stopRefusesUnboundActivityAndMismatchedRunsBeforeSignallingChat() {
        var scan = manualScan(20L, "session-20");
        when(scans.findById(20L)).thenReturn(Optional.of(scan));
        when(chatRuns.activeRunId("session-20")).thenReturn("unrelated");
        assertStopRefused();
        when(chatRuns.activeRunId("session-20")).thenReturn(null);
        when(observations.countByScanId(20L)).thenReturn(1L);
        assertStopRefused();
        scan.setAiRunId("registered");
        when(submissionRepo.find(eq(7L), anyString())).thenReturn(Optional.of(
                new AiChatSubmissionRepository.Entry("digest", "ASSOCIATED", "registered", "other-session")));
        assertStopRefused();
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setActiveSessionId(null);
        assertStopRefused();
        verifyNoInteractions(chatService, targets, audit);
    }

    private void assertStopRefused() {
        assertThatThrownBy(() -> scanService.stop(20L, alice, null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409))
                .hasMessage("SCAN_SUBMISSION_NOT_BOUND");
    }

    @Test
    void stopRechecksALateClaimUnderTheScanLock() {
        var scan = manualScan(20L, "session-20");
        when(scans.findById(20L)).thenReturn(Optional.of(scan));
        when(scans.lockById(20L)).thenAnswer(call -> {
            when(submissionRepo.find(eq(7L), anyString())).thenReturn(Optional.of(
                    new AiChatSubmissionRepository.Entry("digest", "UNKNOWN", null, null)));
            return Optional.of(scan);
        });
        assertStopRefused();
        verify(scans).lockById(20L);
        verifyNoInteractions(chatService, targets, audit);
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
    }

    @Test
    @DisplayName("stop signals chat cancellation and leaves scan RUNNING if run has not yet reached quiescence")
    void stopDistinguishesStillRunningQuiescenceFromClosedScan() {
        HostSecurityScan scan = manualScan(20L, "session-20");
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setAiRunId("run-20");
        when(scans.findById(20L)).thenReturn(Optional.of(scan));
        when(scans.lockById(20L)).thenReturn(Optional.of(scan));
        when(chatRuns.activeRunId("session-20")).thenReturn("run-20");

        HostSecurityScan result = scanService.stop(20L, alice, "127.0.0.1");
        verify(chatService).stopRun("run-20", 7L);
        assertThat(result.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);

        // Once activeRunId clears, stop closes as CANCELLED immediately
        when(chatRuns.activeRunId("session-20")).thenReturn(null);
        when(scans.saveAndFlush(any(HostSecurityScan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(targets.findByScanId(20L)).thenReturn(List.of(scanTarget(20L, "host-1", 3L)));
        HostSecurityScan closed = scanService.stop(20L, alice, "127.0.0.1");
        assertThat(closed.getStatus()).isEqualTo(HostSecurityScanStatus.CANCELLED);
    }

    @Test
    @DisplayName("query service projects current host identity without fabricating missing historical snapshots and filters by hostname/IP")
    void hostIdentityProjectionAndSearch() {
        Agent web1 = new Agent();
        web1.setId("agent-aaa111");
        web1.setHostname("prod-web-01");
        web1.setIp("10.0.1.15");
        web1.setStatus(1);
        when(agents.findAllById(anyCollection())).thenReturn(List.of(web1));
        when(agents.findById("agent-aaa111")).thenReturn(Optional.of(web1));
        var matches = List.of("agent-aaa111", "off-page");
        when(agents.findIdsMatching("%10.0.1%")).thenReturn(matches);
        when(identities.activeGenerations(List.of("agent-aaa111"))).thenReturn(Map.of("agent-aaa111", 4L));
        when(identities.activeGeneration("agent-aaa111")).thenReturn(OptionalLong.of(5L));

        // Legacy scan without hostname/ip in definitionSnapshot keeps snapshotHostname=null
        HostSecurityScan legacyScan = manualScan(30L, "session-30");
        legacyScan.setStatus(HostSecurityScanStatus.COMPLETED);
        legacyScan.setDefinitionSnapshotJson("{\"schemaVersion\":1,\"targets\":[{\"agentId\":\"agent-aaa111\",\"generation\":3}]}");
        when(targets.findByScanId(30L)).thenReturn(List.of(scanTarget(30L, "agent-aaa111", 3L)));

        HostSecurityScanVO scanVo = queryService.scanDetail(legacyScan, legacyScan.getActorUserId());
        assertThat(scanVo.targets()).hasSize(1);
        assertThat(scanVo.targets().get(0).hostname()).isEqualTo("prod-web-01");
        assertThat(scanVo.targets().get(0).ip()).isEqualTo("10.0.1.15");
        assertThat(scanVo.targets().get(0).online()).isTrue();
        assertThat(scanVo.targets().get(0).snapshotHostname()).isNull();
        assertThat(scanVo.targets().get(0).snapshotIp()).isNull();
        assertThat(scanVo.targets().get(0).generationCurrent()).isFalse();

        // Finding host search matches IP via AgentRepository
        HostSecurityFinding f = new HostSecurityFinding();
        f.setId(55L);
        f.setFingerprint("f".repeat(64));
        f.setAgentId("agent-aaa111");
        f.setGeneration(4L);
        f.setSeverity(HostSecuritySeverity.MEDIUM);
        f.setType(HostSecurityFindingType.CONFIGURATION);
        f.setConfidence(HostSecurityConfidence.CONFIRMED);
        f.setDisposition(HostSecurityDisposition.OPEN);
        f.setTitle("SSH password auth enabled");
        f.setSeverityRationale("PasswordAuthentication yes observed on internal interface only");
        when(findings.searchByHostMatch(isNull(), isNull(), eq("%10.0.1%"), eq(matches),
                isNull(), isNull(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(f), PageRequest.of(0, 20), 1));

        var page = queryService.findings(null, null, "10.0.1", null, null, 0, 20);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).hostname()).isEqualTo("prod-web-01");
        assertThat(page.items().get(0).hostIp()).isEqualTo("10.0.1.15");
        assertThat(page.items().get(0).generationCurrent()).isTrue();
        verify(identities, times(2)).activeGenerations(List.of("agent-aaa111"));
        verify(identities, never()).activeGeneration(any());

        var detail = queryService.findingDetail(f);
        verify(identities).activeGeneration("agent-aaa111");
        assertThat(detail.generationCurrent()).isFalse();
        assertThat(detail.severityRationale()).contains("PasswordAuthentication yes");
    }

    @Test
    @DisplayName("AI finding tool captures severityRationale/attackScenario and pins script versions without executing")
    void aiToolCapturesRationaleAndPinsScriptsWithoutExecution() {
        HostSecurityFindingService findingSvc = mock(HostSecurityFindingService.class);
        HostSecurityScriptService scriptSvc = mock(HostSecurityScriptService.class);
        HostSecurityFindingTool tool = new HostSecurityFindingTool(
                findingSvc, queryService, scans, findings, observations, stateEvents,
                sessions, users, new SensitiveDataFilter(), json);
        tool.setScriptService(scriptSvc);

        AiChatSession topSession = new AiChatSession();
        topSession.setId("session-1");
        topSession.setUserId(7L);
        when(sessions.findById("session-1")).thenReturn(Optional.of(topSession));
        HostSecurityScan activeScan = manualScan(50L, "session-1");
        activeScan.setStatus(HostSecurityScanStatus.RUNNING);
        when(scans.sessionBindings("session-1")).thenReturn(List.of(activeScan));

        AiToolContext ctx = new AiToolContext(7L, "127.0.0.1", "session-1",
                new AiToolContext.Global(), ChatExecutionMode.BUILD).withLinks(ChatSessionLinks.forScan(
                        new InvestigationRef(50, 7, HostSecurityScanType.MANUAL, null, null)));
        assertThat(tool.writeCallbacks(ctx)).extracting(c -> c.getToolDefinition().name())
                .contains("createOrUpdateSecurityFinding");

        HostSecurityFinding savedFinding = new HostSecurityFinding();
        savedFinding.setId(301L);
        savedFinding.setSeverity(HostSecuritySeverity.MEDIUM);
        savedFinding.setDisposition(HostSecurityDisposition.OPEN);
        savedFinding.setVersion(1L);
        when(findingSvc.createOrUpdate(any())).thenReturn(new HostSecurityFindingUpsertResult(savedFinding, 401L, true));
        when(scriptSvc.createVersion(eq(301L), any(), any(), any(), eq(activeScan), eq("tc-2"))).thenReturn(
                new HostSecurityScriptVersionVO(901L, 301L, HostSecurityScriptKind.VERIFY, 1,
                        "a".repeat(64), "Verify sshd", null, null,
                        HostSecurityScriptCoverage.FINDING, null, true, 7L, LocalDateTime.now()));

        ToolCallback upsert = Arrays.stream(tool.writeCallbacks(ctx))
                .filter(c -> c.getToolDefinition().name().equals("createOrUpdateSecurityFinding"))
                .findFirst().orElseThrow();

        ServerToolInvocation.call("tc-1", () -> upsert.call("""
                {"title":"SSH PermitRootLogin prohibit-password","description":"sshd -T checked",
                 "severity":"MEDIUM","type":"CONFIGURATION","confidence":"CONFIRMED","agentId":"host-1",
                 "attackScenario":"Requires stolen root SSH private key","severityRationale":"Key-only root login, not password-enabled",
                 "evidenceSummary":"permitrootlogin prohibit-password","evidenceTaskId":"task-1",
                 "verification":{"content":"sshd -T | grep -i permitrootlogin","coverage":"FINDING","purpose":"Check effective sshd PermitRootLogin"}}
                """));

        ArgumentCaptor<HostSecurityFindingCommand> cmd = ArgumentCaptor.forClass(HostSecurityFindingCommand.class);
        verify(findingSvc).createOrUpdate(cmd.capture());
        assertThat(cmd.getValue().severityRationale()).contains("Key-only root login");
        assertThat(cmd.getValue().attackScenario()).contains("Requires stolen root SSH private key");
        verify(scriptSvc).createVersion(eq(301L), argThat(r ->
                r.getKind() == HostSecurityScriptKind.VERIFY
                        && r.getCoverage() == HostSecurityScriptCoverage.FINDING
                        && r.getContent().contains("sshd -T")), any(), eq("127.0.0.1"), eq(activeScan), eq("tc-1"));

        // Loss of the original binding must not silently turn this into an ordinary write.
        when(scans.sessionBindings("session-1")).thenReturn(List.of());
        assertThat(tool.writeCallbacks(ctx)).isEmpty();
        ToolCallback pinScript = Arrays.stream(tool.scriptCallbacks(ctx))
                .filter(c -> c.getToolDefinition().name().equals("saveSecurityFindingScript"))
                .findFirst().orElseThrow();
        assertThatThrownBy(() -> pinScript.call("{\"findingId\":301,\"kind\":\"REMEDIATE\",\"content\":\"fixture\"}"))
                .hasMessageContaining("SCAN_RUN_BINDING_CONFLICT");
        verify(scriptSvc, never()).createVersion(any(), any(), any(), any());
        activeScan.setStatus(HostSecurityScanStatus.COMPLETED);
        activeScan.setActiveSessionId(null);
        when(scans.sessionBindings("session-1")).thenReturn(List.of(activeScan));
        when(observations.existsByScanIdAndFindingId(50L, 301L)).thenReturn(true);
        String pinOut = ServerToolInvocation.call("tc-2", () -> pinScript.call("""
                {"findingId":301,"kind":"REMEDIATE","coverage":"FINDING",
                 "content":"sed -i 's/^PermitRootLogin.*/PermitRootLogin no/' /etc/ssh/sshd_config",
                 "purpose":"Disable root SSH login","preconditions":"Ensure sudo admin account works","impact":"Reloads sshd; existing root keys blocked"}
                """));
        assertThat(pinOut).contains("\"executed\":false");
        verify(scriptSvc).createVersion(eq(301L), any(), any(), any(), eq(activeScan), eq("tc-2"));
    }

    @Test
    @DisplayName("per-severity notification policy routes HIGH->A+B, MEDIUM->A, LOW->board-only")
    void perSeverityNotificationPolicyRouting() throws Exception {
        var policy = HostSecurityNotificationPolicy.parse(json.readTree("""
                {"channelsBySeverity":{"HIGH":["telegram","wecom"],"MEDIUM":["telegram"],"LOW":[]},
                 "events":["FINDING_NEW","SCAN_FAILED"]}
                """));
        assertThat(policy.channelsFor(HostSecuritySeverity.HIGH, HostSecurityNotificationEvent.FINDING_NEW))
                .containsExactlyInAnyOrder("telegram", "wecom");
        assertThat(policy.channelsFor(HostSecuritySeverity.MEDIUM, HostSecurityNotificationEvent.FINDING_NEW))
                .containsExactly("telegram");
        assertThat(policy.channelsFor(HostSecuritySeverity.LOW, HostSecurityNotificationEvent.FINDING_NEW))
                .isEmpty();
        assertThat(policy.allows(HostSecuritySeverity.LOW, HostSecurityNotificationEvent.FINDING_NEW)).isFalse();
    }

    @Test
    @DisplayName("unstarted PENDING scan cannot generate a conclusion report (409 SCAN_NOT_STARTED)")
    void unstartedPendingScanRejectsReportGeneration() {
        HostSecurityReportRepository reportRepo = mock(HostSecurityReportRepository.class);
        HostSecurityReportTransactionService reportTx = new HostSecurityReportTransactionService(
                scans, targets, findings, observations, stateEvents, reportRepo,
                new HostSecurityReportSnapshotBuilder(new SensitiveDataFilter()));

        HostSecurityScan unstarted = manualScan(11L, "chat_empty");
        when(scans.lockById(11L)).thenReturn(Optional.of(unstarted));
        when(targets.findByScanId(11L)).thenReturn(List.of(scanTarget(11L, "host-1", 3L)));
        when(observations.findFindingIdsByScanId(11L)).thenReturn(List.of());

        assertThatThrownBy(() -> reportTx.prepare(11L, 7L, false))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(409);
                    assertThat(ex.getMessage()).contains("SCAN_NOT_STARTED");
                });
    }

    @Test
    @DisplayName("controller exposes /scans/{id}/start, /scans/{id}/stop and active filter with access checks")
    void controllerStartStopAndActiveEndpoints() throws Exception {
        HostSecurityAccess access = mock(HostSecurityAccess.class);
        var controller = new HostSecurityController(scanService, mock(HostSecurityFindingService.class),
                queryService, access, mock(HostSecurityScriptService.class), mock(com.easyshell.server.hostsecurity.report.HostSecurityReportService.class));
        User bob = new User();
        bob.setId(8L);
        bob.setUsername("bob");
        bob.setStatus(1);
        when(users.requireActive(8L)).thenReturn(bob);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver(users))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        // Unauthenticated -> 401
        mvc.perform(post("/api/v1/security/scans/11/start"))
                .andExpect(status().isUnauthorized());

        // Authenticated actor mismatch on start -> 403
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(8L, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        HostSecurityScan scan = manualScan(11L, "s-11");
        when(access.requireScan(eq(11L), any())).thenReturn(scan);
        when(scans.findById(11L)).thenReturn(Optional.of(scan));
        mvc.perform(post("/api/v1/security/scans/11/start"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        // Active filter on GET /scans
        when(scans.findByStatusIn(anyCollection(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));
        mvc.perform(get("/api/v1/security/scans").param("active", "true").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
    }

    @Test
    void activeScanRestrictionsDoNotRemoveDelegationFromAnIndependentChat() throws Exception {
        var ctor = com.easyshell.server.ai.orchestrator.OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (com.easyshell.server.ai.orchestrator.OrchestratorEngine) ctor.newInstance(
                Arrays.stream(ctor.getParameterTypes()).map(type -> mock(type)).toArray());
        var knowledgeTool = new com.easyshell.server.ai.tool.KnowledgeBaseTool(
                mock(com.easyshell.server.ai.knowledge.KnowledgeBaseService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "knowledgeBaseTool", knowledgeTool);
        var delegate = new com.easyshell.server.ai.agent.DelegateTaskTool(
                mock(com.easyshell.server.ai.agent.AgentExecutionResolver.class),
                mock(com.easyshell.server.ai.service.AiDelegatedSessionService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "delegateTaskTool", delegate);

        var reads = mock(com.easyshell.server.ai.tool.scope.ScopedReadToolFactory.class);
        var access = mock(com.easyshell.server.ai.tool.scope.ScopedToolAccess.class);
        engine.setScopedReadTools(reads);
        engine.setScopedToolAccess(access);
        when(reads.createBound(any())).thenReturn(new ToolCallback[0]);

        HostSecurityFindingTool tool = mock(HostSecurityFindingTool.class);
        when(tool.readCallbacks(any())).thenReturn(new ToolCallback[0]);
        when(tool.writeCallbacks(any())).thenReturn(new ToolCallback[0]);
        when(tool.scriptCallbacks(any())).thenReturn(new ToolCallback[0]);
        engine.setHostSecurityFindingTool(tool);

        var scope = new AiToolContext.Resource(new com.easyshell.server.ai.resource.ResourceScope(
                "res", com.easyshell.server.ai.resource.ResourceType.CLUSTER, "1", 0, 7L, "127.0.0.1",
                List.of(new com.easyshell.server.ai.resource.ResourceScope.HostTarget("host-1", 1)), 1));

        AiToolContext normalCtx = new AiToolContext(7L, "127.0.0.1", "scan_ordinary", scope, ChatExecutionMode.BUILD);
        assertThat(Arrays.stream(engine.executionCallbacks(normalCtx, false))
                .map(cb -> cb.getToolDefinition().name()))
                .contains("delegateTask");

        AiToolContext manualScanCtx = new AiToolContext(7L, "127.0.0.1", "chat_sec_active", scope, ChatExecutionMode.BUILD)
                .withLinks(new ChatSessionLinks(null, null, true));
        assertThat(Arrays.stream(engine.executionCallbacks(manualScanCtx, false))
                .map(cb -> cb.getToolDefinition().name()))
                .doesNotContain("delegateTask");

        assertThat(Arrays.stream(engine.executionCallbacks(normalCtx, false))
                .map(cb -> cb.getToolDefinition().name()))
                .contains("delegateTask");
    }

    private static HostSecurityScan manualScan(Long id, String sessionId) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(7L);
        scan.setAiSessionId(sessionId);
        scan.setActiveSessionId(sessionId);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setCoverage("NOT_STARTED");
        scan.setRequestSnapshotJson("{\"schemaVersion\":1,\"objective\":\"Inspect SSH\",\"targetAgentIds\":[\"host-1\"]}");
        scan.setDefinitionSnapshotJson("{\"schemaVersion\":1,\"targets\":[{\"agentId\":\"host-1\",\"generation\":3,\"hostname\":\"web-1\",\"ip\":\"10.0.0.5\"}]}");
        scan.setVersion(0L);
        return scan;
    }

    private static HostSecurityScanTarget scanTarget(Long scanId, String agentId, Long generation) {
        HostSecurityScanTarget target = new HostSecurityScanTarget();
        target.setId(new HostSecurityScanTargetId(scanId, agentId, generation));
        target.setState(HostSecurityScanTargetState.PENDING);
        return target;
    }
}
