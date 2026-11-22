package com.easyshell.server.hostsecurity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.security.ActiveUser;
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
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final HostSecurityScanAdmissionWriter writer = mock(HostSecurityScanAdmissionWriter.class);
    private final HostSecurityScanService service =
            new HostSecurityScanService(scans, identities, writer, new ObjectMapper());

    private final ActiveUser actor = new ActiveUser(7L, "alice");
    private static final String KEY = "scan-submission-key-0001";

    @BeforeEach
    void setup() {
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

    private static HostSecurityScanCreateRequest request(String... targets) {
        HostSecurityScanCreateRequest request = new HostSecurityScanCreateRequest();
        request.setAiSessionId("session-1");
        request.setObjective("Investigate the suspicious service");
        request.setScope("Local host only");
        request.setTargetAgentIds(List.of(targets));
        return request;
    }
}
