package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-1 scan service — idempotent admission and frozen generations")
class HostSecurityScanServiceTest {

    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final HostSecurityScanAdmissionWriter writer = mock(HostSecurityScanAdmissionWriter.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AgentConnectionProbe agentConnections = mock(AgentConnectionProbe.class);
    private final HostSecurityScanService service = new HostSecurityScanService(
            scans, targets, identities, writer, new ObjectMapper(), users, audit, sessions);

    private final ActiveUser actor = new ActiveUser(7L, "alice");
    private static final String KEY = "scan-submission-key-0001";

    @BeforeEach
    void setup() {
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
        service.setAgentConnections(agentConnections);
        when(agentConnections.isConnected(anyString())).thenReturn(true);
        when(sessions.findById("session-1")).thenReturn(Optional.of(session("session-1", 7L)));
        when(identities.activeGeneration(anyString())).thenReturn(OptionalLong.of(3L));
        when(writer.admit(any(HostSecurityScan.class), anyList(), eq("alice"), any()))
                .thenAnswer(invocation -> {
                    HostSecurityScan scan = invocation.getArgument(0);
                    scan.setId(42L);
                    return scan;
                });
    }

    @Test
    @DisplayName("admission freezes each target generation and stores session/actor snapshots")
    void admissionFreezesTargets() {
        HostSecurityScan scan = service.create(request("host-1", "host-2"), KEY, actor, "127.0.0.1");

        assertThat(scan.getId()).isEqualTo(42L);
        assertThat(scan.getScanType()).isEqualTo(HostSecurityScanType.MANUAL);
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
        assertThat(scan.getActorUserId()).isEqualTo(7L);
        assertThat(scan.getAiSessionId()).isEqualTo("session-1");
        assertThat(scan.getActiveSessionId()).isEqualTo("session-1");
        assertThat(scan.getSubmissionKeyDigest()).hasSize(64);
        assertThat(scan.getRequestDigest()).hasSize(64);
        assertThat(scan.getRequestSnapshotJson()).contains("host-1", "host-2", "\"objective\"");
        assertThat(scan.getDefinitionSnapshotJson()).contains("\"generation\":3");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<HostSecurityScanAdmissionWriter.TargetGeneration>> targets =
                ArgumentCaptor.forClass(List.class);
        verify(writer).admit(eq(scan), targets.capture(), eq("alice"), eq("127.0.0.1"));
        assertThat(targets.getValue()).extracting(HostSecurityScanAdmissionWriter.TargetGeneration::agentId)
                .containsExactly("host-1", "host-2");
        assertThat(targets.getValue()).extracting(HostSecurityScanAdmissionWriter.TargetGeneration::generation)
                .containsExactly(3L, 3L);
    }

    @Test
    @DisplayName("actor can bind a scan to their own session")
    void ownSessionAccepted() {
        HostSecurityScan scan = service.create(request("host-1"), KEY, actor, null);

        assertThat(scan.getId()).isEqualTo(42L);
        verify(writer).admit(any(HostSecurityScan.class), anyList(), eq("alice"), any());
    }

    @Test
    @DisplayName("another account's session is rejected before any scan, target or audit write")
    void foreignSessionRejectedWithoutSideEffects() {
        when(sessions.findById("session-1")).thenReturn(Optional.of(session("session-1", 8L)));
        HostSecurityScan otherScan = scan(77L, HostSecurityScanStatus.RUNNING);
        otherScan.setActiveSessionId("session-1");
        when(scans.findByActiveSessionId("session-1")).thenReturn(Optional.of(otherScan));

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);

        assertThat(otherScan.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        assertThat(otherScan.getActiveSessionId()).isEqualTo("session-1");
        verifyNoInteractions(writer, audit);
        verify(scans, never()).findByActiveSessionId(anyString());
        verify(scans, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("a missing session is rejected before any scan, target or audit write")
    void missingSessionRejectedWithoutSideEffects() {
        when(sessions.findById("session-1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);

        verifyNoInteractions(writer, audit);
        verify(scans, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("same Idempotency-Key and request returns the same scan without a second insert")
    void sameKeyAndRequestReplays() {
        HostSecurityScan first = service.create(request("host-1"), KEY, actor, null);
        when(scans.findByActorUserIdAndSubmissionKeyDigest(eq(7L), anyString()))
                .thenReturn(Optional.of(first));

        HostSecurityScan second = service.create(request("host-1"), KEY, actor, null);

        assertThat(second.getId()).isEqualTo(first.getId());
        verify(writer, times(1)).admit(any(), anyList(), anyString(), any());
    }

    @Test
    void modelAndEffortBelongToTheOriginalRequest() {
        var input = request("host-1");
        input.setProvider("connection-a");
        input.setModel("selected");
        input.setReasoningEffort("medium");
        var first = service.create(input, KEY, actor, null);
        assertThat(first.getRequestSnapshotJson()).contains("\"provider\":\"connection-a\"",
                "\"model\":\"selected\"", "\"reasoningEffort\":\"medium\"");
        when(scans.findByActorUserIdAndSubmissionKeyDigest(eq(7L), anyString())).thenReturn(Optional.of(first));
        input.setReasoningEffort("high");
        assertThatThrownBy(() -> service.create(input, KEY, actor, null))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        input.setReasoningEffort("unknown");
        assertThatThrownBy(() -> service.create(input, KEY, actor, null))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(400));
        verify(writer, times(1)).admit(any(), anyList(), anyString(), any());
    }

    @Test
    @DisplayName("same Idempotency-Key with a different request is a 409 conflict")
    void sameKeyDifferentRequestConflicts() {
        HostSecurityScan existing = new HostSecurityScan();
        existing.setRequestDigest("0".repeat(64));
        when(scans.findByActorUserIdAndSubmissionKeyDigest(eq(7L), anyString()))
                .thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("one session cannot admit a second active scan")
    void oneActiveScanPerSession() {
        HostSecurityScan existing = new HostSecurityScan();
        existing.setId(9L);
        when(scans.findByActiveSessionId("session-1")).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("target admission depends on its live connection and generation")
    void admissionDoesNotRequireBoundAuthentication() {
        assertThat(service.create(request("host-1"), KEY, actor, null).getId()).isEqualTo(42L);
        verify(agentConnections).isConnected("host-1");
    }

    @Test
    @DisplayName("an offline target is rejected before admission")
    void offlineTargetRejected() {
        when(agentConnections.isConnected("host-1")).thenReturn(false);

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, null))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getMessage()).contains("TARGET_NOT_CONNECTED: host-1");
                });
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("target without an active generation is rejected before persistence")
    void inactiveTargetRejected() {
        when(identities.activeGeneration("host-1")).thenReturn(OptionalLong.empty());

        assertThatThrownBy(() -> service.create(request("host-1"), KEY, actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("duplicate target ids are collapsed before generation resolution")
    void duplicateTargetsCollapsed() {
        service.create(request("host-1", "host-1"), KEY, actor, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<HostSecurityScanAdmissionWriter.TargetGeneration>> targets =
                ArgumentCaptor.forClass(List.class);
        verify(writer).admit(any(), targets.capture(), anyString(), any());
        assertThat(targets.getValue()).hasSize(1);
    }

    @Test
    @DisplayName("missing or malformed Idempotency-Key is a 400")
    void invalidKeyRejected() {
        assertThatThrownBy(() -> service.create(request("host-1"), null, actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        assertThatThrownBy(() -> service.create(request("host-1"), "short", actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("first finding write marks a pending scan RUNNING once and audits the start")
    void markRunningStartsPendingScan() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.PENDING);
        when(scans.findById(42L)).thenReturn(Optional.of(scan));

        HostSecurityScan running = service.markRunning(42L, 7L, "127.0.0.1");

        assertThat(running.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        assertThat(running.getStartedAt()).isNotNull();
        assertThat(running.getActiveSessionId()).isEqualTo("session-1");
        verify(scans).save(scan);
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_SCAN_START"),
                eq("host_security_scan"), eq("42"), eq("from=PENDING"), eq("127.0.0.1"), eq("success"));

        service.markRunning(42L, 7L, "127.0.0.1");
        verify(scans, times(1)).save(scan);
        verify(audit, times(1)).logSync(eq(7L), anyString(), eq("SECURITY_SCAN_START"),
                anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("markRunning rejects another actor and a finished scan")
    void markRunningRejectsActorAndTerminal() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.PENDING);
        when(scans.findById(42L)).thenReturn(Optional.of(scan));

        assertThatThrownBy(() -> service.markRunning(42L, 8L, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(403);

        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        assertThatThrownBy(() -> service.markRunning(42L, 7L, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verify(scans, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("manual finish fails closed without evidence and clears the active session binding")
    void finishWithoutEvidenceClearsActiveSessionWithoutCompletion() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.PENDING);
        scan.setCoverage("NOT_STARTED");
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        HostSecurityScanTarget first = new HostSecurityScanTarget(42L, "host-1", 3L);
        HostSecurityScanTarget second = new HostSecurityScanTarget(42L, "host-2", 3L);
        second.setState(HostSecurityScanTargetState.RUNNING);
        assertThat(first.getState()).isEqualTo(HostSecurityScanTargetState.PENDING);
        assertThat(second.getState()).isEqualTo(HostSecurityScanTargetState.RUNNING);
        when(targets.findByScanId(42L)).thenReturn(List.of(first, second));

        HostSecurityScan finished = service.finish(42L, actor, HostSecurityScanStatus.COMPLETED, "127.0.0.1");

        assertThat(finished.getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        assertThat(finished.getActiveSessionId()).isNull();
        assertThat(finished.getFinishedAt()).isNotNull();
        assertThat(finished.getCoverage()).isEqualTo("NOT_STARTED");
        assertThat(first.getState()).isEqualTo(HostSecurityScanTargetState.FAILED);
        assertThat(second.getState()).isEqualTo(HostSecurityScanTargetState.FAILED);
        verify(targets).saveAll(List.of(first, second));
        verify(scans).saveAndFlush(scan);
        verify(audit).log(eq(7L), eq("alice"), eq("SECURITY_SCAN_FINISH"),
                eq("host_security_scan"), eq("42"), eq("from=PENDING;to=FAILED;targets=FAILED;reason=completion-without-target-evidence"),
                eq("127.0.0.1"), eq("success"));
    }

    @Test
    @DisplayName("cancelled finish cancels every target but keeps the active session cleared")
    void finishCancelledTargets() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.PENDING);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        HostSecurityScanTarget target = new HostSecurityScanTarget(42L, "host-1", 3L);
        when(targets.findByScanId(42L)).thenReturn(List.of(target));

        HostSecurityScan finished = service.finish(42L, actor, HostSecurityScanStatus.CANCELLED, null);

        assertThat(finished.getStatus()).isEqualTo(HostSecurityScanStatus.CANCELLED);
        assertThat(finished.getActiveSessionId()).isNull();
        assertThat(target.getState()).isEqualTo(HostSecurityScanTargetState.CANCELLED);
        verify(targets).saveAll(List.of(target));
        verify(audit).log(eq(7L), eq("alice"), eq("SECURITY_SCAN_FINISH"),
                eq("host_security_scan"), eq("42"), eq("from=PENDING;to=CANCELLED;targets=CANCELLED"),
                isNull(), eq("success"));
    }

    @Test
    @DisplayName("an active investigation must be stopped before its record can be archived")
    void finishRejectsActiveScan() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.RUNNING);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));

        assertThatThrownBy(() -> service.finish(42L, actor, HostSecurityScanStatus.CANCELLED, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verify(scans, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("lifecycle transitions for a missing scan are a 404")
    void lifecycleMissingScanIs404() {
        when(scans.findById(99L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.markRunning(99L, 7L, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);
        assertThatThrownBy(() -> service.finish(99L, actor, HostSecurityScanStatus.CANCELLED, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);
    }

    @Test
    @DisplayName("finish requires the scan actor, a live scan and an allowed terminal status")
    void finishGuards() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.RUNNING);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));

        assertThatThrownBy(() -> service.finish(42L, new ActiveUser(8L, "bob"),
                HostSecurityScanStatus.CANCELLED, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(403);
        assertThatThrownBy(() -> service.finish(42L, actor,
                HostSecurityScanStatus.PARTIAL, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);

        scan.setStatus(HostSecurityScanStatus.CANCELLED);
        assertThatThrownBy(() -> service.finish(42L, actor,
                HostSecurityScanStatus.COMPLETED, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verify(scans, never()).saveAndFlush(any());
        verifyNoInteractions(audit);
    }


    @Test
    @DisplayName("continuing a failed investigation rebinds only the latest manual scan")
    void resumesFailedManualScanFromSession() {
        HostSecurityScan scan = scan(42L, HostSecurityScanStatus.FAILED);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setAiRunId("run-old");
        scan.setAiTurnId("turn-old");
        scan.setActiveSessionId(null);
        scan.setFinishedAt(java.time.LocalDateTime.now());
        HostSecurityScanTarget first = new HostSecurityScanTarget(42L, "host-1", 3L);
        first.setState(HostSecurityScanTargetState.FAILED);
        HostSecurityScanTarget second = new HostSecurityScanTarget(42L, "host-2", 3L);
        second.setState(HostSecurityScanTargetState.COMPLETED);
        when(scans.findFirstByAiSessionIdAndScanTypeOrderByIdDesc(
                "session-1", HostSecurityScanType.MANUAL)).thenReturn(Optional.of(scan));
        when(scans.findByActiveSessionId("session-1")).thenReturn(Optional.empty());
        when(targets.findByScanId(42L)).thenReturn(List.of(first, second));

        Optional<HostSecurityScan> resumed = service.resumeFromSession(
                "session-1", "run-new", "turn-new", "127.0.0.1");

        assertThat(resumed).contains(scan);
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        assertThat(scan.getActiveSessionId()).isEqualTo("session-1");
        assertThat(scan.getAiRunId()).isEqualTo("run-new");
        assertThat(scan.getAiTurnId()).isEqualTo("turn-new");
        assertThat(scan.getFinishedAt()).isNull();
        assertThat(first.getState()).isEqualTo(HostSecurityScanTargetState.RUNNING);
        assertThat(second.getState()).isEqualTo(HostSecurityScanTargetState.COMPLETED);
        verify(scans).saveAndFlush(scan);
        verify(targets).saveAll(List.of(first, second));
        verify(audit).log(eq(7L), eq("alice"), eq("SECURITY_SCAN_RESUME"),
                eq("host_security_scan"), eq("42"), eq("from=FAILED;run=run-new"),
                eq("127.0.0.1"), eq("success"));
    }

    @Test
    @DisplayName("an unstarted or still-active scan is never revived by a chat message")
    void resumeGuardsUnknownAndActiveScans() {
        HostSecurityScan unstarted = scan(42L, HostSecurityScanStatus.FAILED);
        unstarted.setScanType(HostSecurityScanType.MANUAL);
        unstarted.setAiRunId(null);
        unstarted.setActiveSessionId(null);
        when(scans.findFirstByAiSessionIdAndScanTypeOrderByIdDesc(
                "session-1", HostSecurityScanType.MANUAL)).thenReturn(Optional.of(unstarted));
        assertThat(service.resumeFromSession("session-1", "run-new", "turn-new", null)).isEmpty();

        HostSecurityScan active = scan(42L, HostSecurityScanStatus.FAILED);
        active.setScanType(HostSecurityScanType.MANUAL);
        active.setAiRunId("run-old");
        when(scans.findByActiveSessionId("session-1")).thenReturn(Optional.of(active));
        assertThat(service.resumeFromSession("session-1", "run-new", "turn-new", null)).isEmpty();

        verify(scans, never()).saveAndFlush(any());
        verifyNoInteractions(audit);
    }

    private static AiChatSession session(String id, Long userId) {
        AiChatSession session = new AiChatSession();
        session.setId(id);
        session.setUserId(userId);
        session.setTitle("session");
        return session;
    }

    private static HostSecurityScan scan(Long id, HostSecurityScanStatus status) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setActiveSessionId("session-1");
        scan.setStatus(status);
        return scan;
    }

    private static HostSecurityScanCreateRequest request(String... targets) {
        HostSecurityScanCreateRequest request = new HostSecurityScanCreateRequest();
        request.setAiSessionId("session-1");
        request.setObjective("Investigate the suspicious service");
        request.setScope("Local host only");
        request.setTargetAgentIds(List.of(targets));
        return request;
    }
}
