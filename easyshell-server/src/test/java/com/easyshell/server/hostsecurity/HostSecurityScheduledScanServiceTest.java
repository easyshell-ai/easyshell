package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-3 scheduled scan admission and terminal state")
class HostSecurityScheduledScanServiceTest {
    private static final HostSecurityScanAdmissionWriter.ScheduleRef PLAN =
            new HostSecurityScanAdmissionWriter.ScheduleRef(5, 1, false);
    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final HostSecurityScanAdmissionWriter writer = mock(HostSecurityScanAdmissionWriter.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final HostSecurityScanService service = new HostSecurityScanService(
            scans, targets, identities, writer, new ObjectMapper(), users, audit, sessions);

    @BeforeEach
    void setup() {
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
        AiChatSession session = new AiChatSession();
        session.setId("scan_5_7");
        session.setUserId(7L);
        when(sessions.findById("scan_5_7")).thenReturn(Optional.of(session));
        when(writer.admitScheduled(eq(PLAN), any(HostSecurityScan.class), anyList(), eq("alice"), any()))
                .thenAnswer(invocation -> {
                    HostSecurityScan admitted = invocation.getArgument(1);
                    admitted.setId(88L);
                    return admitted;
                });
    }

    @Test
    @DisplayName("scheduled admission is PENDING, freezes occurrence/targets and reserves the plan")
    void scheduledAdmissionFreezesOccurrenceAndReservesPlan() {
        var admission = service.admitScheduled(7L, "alice", "scan_5_7", PLAN, "occ-1",
                "security:5:1795316400:v1", "{\"objective\":\"check ssh\",\"targetAgentIds\":[\"host-1\"]}",
                "{\"definitionVersion\":1}",
                List.of(new HostSecurityScanAdmissionWriter.TargetGeneration("host-1", 9L)), "scheduler");

        HostSecurityScan scan = admission.scan();
        assertThat(admission.created()).isTrue();
        assertThat(scan.getScanType()).isEqualTo(HostSecurityScanType.SCHEDULED);
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
        assertThat(scan.getOccurrenceId()).isEqualTo("occ-1");
        assertThat(scan.getScheduledTaskId()).isEqualTo(5L);
        assertThat(scan.getActiveSessionId()).isEqualTo("scan_5_7");
        assertThat(scan.getActiveScheduleKey()).isEqualTo("scheduled_task:5");
        assertThat(scan.getSubmissionKeyDigest()).hasSize(64);
        assertThat(scan.getRequestDigest()).hasSize(64);
        assertThat(scan.getDefinitionSnapshotJson()).contains("definitionVersion");
    }

    @Test
    @DisplayName("same occurrence key replays without creating a second scan")
    void sameOccurrenceReplays() {
        HostSecurityScan existing = new HostSecurityScan();
        existing.setId(88L);
        existing.setActorUserId(7L);
        String requestJson = "{\"objective\":\"check ssh\",\"targetAgentIds\":[\"host-1\"]}";
        existing.setRequestDigest(sha256(requestJson));
        when(scans.findByActorUserIdAndSubmissionKeyDigest(eq(7L), anyString()))
                .thenReturn(Optional.of(existing));

        var admission = service.admitScheduled(7L, "alice", "scan_5_7", PLAN, "occ-1",
                "security:5:1795316400:v1", requestJson, "{}",
                List.of(), "scheduler");

        assertThat(admission.created()).isFalse();
        assertThat(admission.scan().getId()).isEqualTo(88L);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("running/waiting/terminal transitions keep or clear the schedule reservation")
    void lifecycleKeepsWaitingAndClearsTerminal() {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(88L);
        scan.setActorUserId(7L);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setAiSessionId("scan_5_7");
        scan.setActiveSessionId("scan_5_7");
        scan.setActiveScheduleKey("scheduled_task:5");
        when(scans.findById(88L)).thenReturn(Optional.of(scan));
        when(scans.lockById(88L)).thenReturn(Optional.of(scan));
        HostSecurityScanTarget target = new HostSecurityScanTarget(88L, "host-1", 9L);
        when(targets.findByScanId(88L)).thenReturn(List.of(target));

        service.bindInitialRun(88L, 7L, "scan_5_7", "run-1", "scheduler", java.util.Map.of("host-1", 9L));
        verify(writer).lockGenerations(java.util.Map.of("host-1", 9L));
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        assertThat(target.getState()).isEqualTo(HostSecurityScanTargetState.RUNNING);

        service.markWaiting(88L, "chat-event");
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        assertThat(scan.getActiveSessionId()).isEqualTo("scan_5_7");
        assertThat(scan.getActiveScheduleKey()).isEqualTo("scheduled_task:5");
        assertThat(scan.getFinishedAt()).isNull();
        assertThat(target.getState()).isEqualTo(HostSecurityScanTargetState.WAITING);

        service.closeScheduled(88L, HostSecurityScanStatus.COMPLETED, "chat-run:COMPLETED", "chat-event");
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        assertThat(scan.getActiveSessionId()).isNull();
        assertThat(scan.getActiveScheduleKey()).isNull();
        assertThat(scan.getFinishedAt()).isNotNull();
        assertThat(target.getState()).isEqualTo(HostSecurityScanTargetState.FAILED);
        verify(audit).log(eq(7L), eq("alice"), eq("SECURITY_SCAN_WAITING"), eq("host_security_scan"),
                eq("88"), anyString(), eq("chat-event"), eq("success"));
    }

    @Test
    @DisplayName("a late terminal event cannot reopen or rewrite a finished scan")
    void lateEventIsIdempotent() {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(88L);
        scan.setActorUserId(7L);
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        scan.setFinishedAt(java.time.LocalDateTime.now());
        when(scans.lockById(88L)).thenReturn(Optional.of(scan));

        service.closeScheduled(88L, HostSecurityScanStatus.FAILED, "late", "chat-event");

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.COMPLETED);
        verify(scans, never()).saveAndFlush(scan);
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
