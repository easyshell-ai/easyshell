package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-3 scheduled security execution — stable occurrence, overlap and chat admission")
class AiSecurityScanScheduleServiceTest {
    private final AiScheduledTaskRepository scheduledTasks = mock(AiScheduledTaskRepository.class);
    private final AiScheduleOccurrenceService occurrences = mock(AiScheduleOccurrenceService.class);
    private final ScheduledTargetResolver targetResolver = mock(ScheduledTargetResolver.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final HostSecurityScanService scans = mock(HostSecurityScanService.class);
    private final HostSecurityScanRepository scanRepository = mock(HostSecurityScanRepository.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AiSessionWorkspaceService workspaces = mock(AiSessionWorkspaceService.class);
    private final AiChatService chatService = mock(AiChatService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final AiSecurityScanScheduleService service = new AiSecurityScanScheduleService(
            scheduledTasks, occurrences, targetResolver, identities, scans, scanRepository,
            sessions, workspaces, chatService, users, audit,
            new com.easyshell.server.ai.security.SensitiveDataFilter(), new ObjectMapper());

    @BeforeEach
    void setup() {
        service.setAgents(agents);
        Agent host1 = new Agent();
        host1.setId("host-1");
        host1.setHostname("prod-sec-01");
        host1.setIp("10.10.0.12");
        when(agents.findAllById(anyCollection())).thenReturn(List.of(host1));
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
        when(targetResolver.resolve(any())).thenReturn(List.of("host-1"));
        when(identities.activeGeneration("host-1")).thenReturn(OptionalLong.of(9L));
        when(occurrences.claimSecurity(anyLong(), anyString(), any(), anyInt(), anyString(), anyString()))
                .thenReturn("occ-1");
        AiChatSession session = new AiChatSession();
        session.setId("scan_occ-1");
        session.setUserId(7L);
        when(sessions.findById("scan_occ-1")).thenReturn(Optional.of(session));
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(88L);
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        when(scans.admitScheduled(anyLong(), anyString(), anyString(), anyLong(), anyString(), anyString(),
                anyString(), anyString(), anyList(), anyString()))
                .thenReturn(new HostSecurityScanService.ScheduledAdmission(scan, true));
        when(chatService.startRun(any(AiChatRequest.class), eq(7L), eq("scheduler"), any()))
                .thenAnswer(invocation -> {
                    invocation.<java.util.function.BiConsumer<String, String>>getArgument(3)
                            .accept("run-1", "scan_occ-1");
                    verify(scans).bindInitialRun(88L, 7L, "scan_occ-1", "run-1", "scheduler");
                    return new AiChatRuns.Snapshot("run-1", "scan_occ-1", "RUNNING", 0, 0,
                            "", false, List.of(), "RUN");
                });
    }

    @Test
    @DisplayName("one stable occurrence starts exactly one run in its own chat session")
    void startsOneStableOccurrence() {
        AiScheduledTask task = task();
        service.execute(task, false, null);

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> definition = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> targets = ArgumentCaptor.forClass(String.class);
        verify(occurrences).claimSecurity(eq(5L), key.capture(), any(Instant.class), eq(1),
                definition.capture(), targets.capture());
        assertThat(key.getValue()).startsWith("security:5:").endsWith(":v1");
        assertThat(definition.getValue()).contains("HOST_SECURITY_H3", "\"objective\":\"check ssh\"",
                "\"hostname\":\"prod-sec-01\"", "\"ip\":\"10.10.0.12\"");
        assertThat(targets.getValue()).contains("\"generation\":9", "\"hostname\":\"prod-sec-01\"");
        verify(identities, times(1)).activeGeneration("host-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<HostSecurityScanAdmissionWriter.TargetGeneration>> frozen =
                ArgumentCaptor.forClass(List.class);
        verify(scans).admitScheduled(eq(7L), eq("alice"), eq("scan_occ-1"), eq(5L), eq("occ-1"),
                anyString(), anyString(), anyString(), frozen.capture(), eq("scheduler"));
        assertThat(frozen.getValue()).extracting(HostSecurityScanAdmissionWriter.TargetGeneration::agentId)
                .containsExactly("host-1");
        assertThat(frozen.getValue()).extracting(HostSecurityScanAdmissionWriter.TargetGeneration::generation)
                .containsExactly(9L);

        ArgumentCaptor<AiChatRequest> chat = ArgumentCaptor.forClass(AiChatRequest.class);
        verify(chatService).startRun(chat.capture(), eq(7L), eq("scheduler"), any());
        assertThat(chat.getValue().getSessionId()).isEqualTo("scan_occ-1");
        assertThat(chat.getValue().getTargetAgentIds()).containsExactly("host-1");
        assertThat(chat.getValue().getProvider()).isEqualTo("provider-a");
        assertThat(chat.getValue().getModel()).isEqualTo("model-a");
        assertThat(chat.getValue().getMessage()).contains("check ssh", "Scope: linux");
        verify(occurrences).sentScan("occ-1", 88L, null);
        verify(scans).bindInitialRun(88L, 7L, "scan_occ-1", "run-1", "scheduler");
        verify(occurrences).attachRun("occ-1", "run-1");
        assertThat(task.getLastRunAt()).isNotNull();
    }

    @Test
    @DisplayName("a duplicate trigger with the already-claimed stable key starts no second run")
    void duplicateTriggerReturnsBeforeAdmission() {
        when(occurrences.claimSecurity(anyLong(), anyString(), any(), anyInt(), anyString(), anyString()))
                .thenReturn(null);

        service.execute(task(), false, null);

        verify(occurrences, never()).sentScan(anyString(), anyLong(), anyString());
        verifyNoInteractions(scans, chatService);
    }

    @Test
    @DisplayName("an active scan for the same plan is SKIPPED_OVERLAP and never starts a run")
    void overlapSkipsWithoutRun() {
        HostSecurityScan active = new HostSecurityScan();
        active.setId(99L);
        active.setStatus(HostSecurityScanStatus.RUNNING);
        when(scanRepository.findFirstByScheduledTaskIdAndStatusInOrderByIdDesc(eq(5L), anyList()))
                .thenReturn(Optional.of(active));

        service.execute(task(), false, null);

        verify(occurrences).skippedOverlap(eq("occ-1"), contains("PENDING/RUNNING/WAITING"), eq(99L));
        verify(audit).log(eq(7L), eq("alice"), eq("SECURITY_SCAN_SCHEDULE_SKIPPED"),
                eq("ai_scheduled_task"), eq("5"), contains("SKIPPED_OVERLAP"), eq("scheduler"), eq("failure"));
        verifyNoInteractions(scans, chatService);
    }

    @Test
    @DisplayName("an active WAITING scan for the same plan also blocks the next cron")
    void waitingScanSkipsOverlap() {
        HostSecurityScan active = new HostSecurityScan();
        active.setId(100L);
        active.setStatus(HostSecurityScanStatus.WAITING);
        when(scanRepository.findFirstByScheduledTaskIdAndStatusInOrderByIdDesc(eq(5L), anyList()))
                .thenReturn(Optional.of(active));

        service.execute(task(), false, null);

        verify(occurrences).skippedOverlap(eq("occ-1"), contains("PENDING/RUNNING/WAITING"), eq(100L));
        verifyNoInteractions(scans, chatService);
    }

    @Test
    @DisplayName("no active target generation is recorded and not retried")
    void inactiveTargetSkipsWithoutRun() {
        when(identities.activeGeneration("host-1")).thenReturn(OptionalLong.empty());

        service.execute(task(), false, null);

        verify(occurrences).skipped(eq("occ-1"), contains("TARGET_NOT_ACTIVE: host-1"));
        verifyNoInteractions(scans, chatService);
    }

    @Test
    @DisplayName("disabled execution account is recorded and not retried")
    void disabledActorSkipsWithoutRun() {
        when(users.requireActive(7L)).thenThrow(new BusinessException(403, "inactive"));

        service.execute(task(), false, null);

        verify(occurrences).skipped("occ-1", "EXECUTION_ACCOUNT_DISABLED");
        verifyNoInteractions(scans, chatService);
    }

    @Test
    @DisplayName("invalid typed policy is recorded instead of guessing a scope")
    void invalidPolicySkipsWithoutRun() {
        AiScheduledTask task = task();
        task.setSecurityPolicyJson("{not-json");

        service.execute(task, false, null);

        verify(occurrences).skipped("occ-1", "INVALID_SECURITY_POLICY");
        verifyNoInteractions(scans, chatService);
    }

    private static AiScheduledTask task() {
        AiScheduledTask task = new AiScheduledTask();
        task.setId(5L);
        task.setName("nightly security");
        task.setTaskType(AiScheduledTask.SECURITY_SCAN);
        task.setCronExpression("0 0 3 * * *");
        task.setTimeZone("UTC");
        task.setTargetType("agent");
        task.setTargetIds("host-1");
        task.setEnabled(true);
        task.setExecutionUserId(7L);
        task.setDefinitionVersion(1);
        task.setSecurityPolicyJson("{\"objective\":\"check ssh\",\"scope\":\"linux\","
                + "\"executionMode\":\"BUILD\",\"provider\":\"provider-a\",\"model\":\"model-a\","
                + "\"notifyPolicy\":{\"HIGH\":[\"inapp\"]}}");
        return task;
    }
}
