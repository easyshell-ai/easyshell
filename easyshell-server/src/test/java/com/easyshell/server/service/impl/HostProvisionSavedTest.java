package com.easyshell.server.service.impl;

import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.entity.HostCredential;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.provision.HostCsvImport;
import com.easyshell.server.util.CryptoUtils;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostProvisionSavedTest {
    private final HostCredentialRepository credentials = mock(HostCredentialRepository.class);
    private final CryptoUtils crypto = mock(CryptoUtils.class);
    private final HostProvisionServiceImpl service = new HostProvisionServiceImpl(credentials,
            mock(AgentRepository.class), crypto, mock(TransactionTemplate.class), mock(SavedHostTargets.class));
    HostProvisionSavedTest() {
        ReflectionTestUtils.setField(service, "users", mock(LiteUserAccess.class));
        ReflectionTestUtils.setField(service, "attempts", mock(com.easyshell.server.service.provision.HostProvisionAttempts.class));
        ReflectionTestUtils.setField(service,"audit",mock(com.easyshell.server.service.AuditLogService.class));
        var bootstrap = mock(com.easyshell.server.service.AgentBootstrapService.class);
        when(bootstrap.createInstallSession(anyString(), any(), eq("INSTALL"), anyLong(), anyString()))
                .thenReturn(new com.easyshell.server.service.AgentBootstrapService.Created(
                        "session-1", "token", "ag-test", "legacy", "INSTALL", null, null,
                        "https://example.test", null, null, List.of()));
        ReflectionTestUtils.setField(service,"bootstrap",bootstrap);
        var user=new com.easyshell.server.model.entity.User(); user.setId(7L);user.setUsername("test-account");
        var access=(LiteUserAccess)ReflectionTestUtils.getField(service,"users");
        when(access.requireActive((org.springframework.security.core.Authentication)isNull())).thenReturn(user);
    }
    private HostProvisionRequest request() {
        var request = new HostProvisionRequest(); request.setIp(" Example.COM ");
        request.setSshUsername("root"); request.setSshPassword("synthetic-test-only"); return request;
    }
    @Test void savesWithoutDeploymentAndNeverReturnsSecrets() {
        when(credentials.save(any())).thenAnswer(call -> { HostCredential c=call.getArgument(0);c.setId(1L);return c; });
        var request = request();
        assertThat(request.getDeployNow()).isFalse();
        var result = service.provision(request);
        assertThat(result.getIp()).isEqualTo("example.com");
        assertThat(result.getProvisionStatus()).isEqualTo("SAVED");
        verify(crypto).encrypt("synthetic-test-only");
        verify(credentials, never()).delete(any());
    }
    @Test void rejectsMalformedTargetAddresses() {
        for (String ip : List.of("a..b", "-bad.example", "bad-.example", "999.999.999.999", "bad host", "[::1]", "2001:::1")) {
            var candidate = request();
            candidate.setIp(ip);
            assertThatThrownBy(() -> service.provision(candidate)).hasMessage("INVALID_TARGET_ADDRESS");
        }
        var ipv6 = request();
        ipv6.setIp("2001:db8::1");
        when(credentials.save(any())).thenAnswer(call -> {
            HostCredential saved = call.getArgument(0);
            saved.setId(9L);
            return saved;
        });
        assertThat(service.provision(ipv6).getIp()).isEqualTo("2001:db8::1");
    }

    @Test void liveDuplicatesAreConflictWithoutReplacement() {
        var active = new HostCredential(); active.setId(2L); active.setIp("example.com");
        active.setProvisionStatus("SAVED");
        when(credentials.findByIpIgnoreCaseAndSshPortAndArchivedAtIsNull("example.com", 22)).thenReturn(List.of(active));
        assertThatThrownBy(() -> service.provision(request())).hasMessage("TARGET_ALREADY_SAVED");
        verify(credentials, never()).save(any()); verify(credentials, never()).delete(any());
        verifyNoInteractions(crypto);
    }

    @Test void ambiguousInstallationLinkBlocksReplacementEvenWhenNoAgentCanBeDisplayed() {
        var existing = new HostCredential();
        existing.setId(2L);
        existing.setIp("example.com");
        existing.setProvisionStatus("INTERRUPTED_UNKNOWN");
        when(credentials.findByIpIgnoreCaseAndSshPortAndArchivedAtIsNull("example.com", 22)).thenReturn(List.of(existing));
        var attempts = (com.easyshell.server.service.provision.HostProvisionAttempts)
                ReflectionTestUtils.getField(service, "attempts");
        when(attempts.hasPossibleLink(2L)).thenReturn(true);
        assertThatThrownBy(() -> service.provision(request())).hasMessage("TARGET_ALREADY_SAVED");
        verify(credentials, never()).save(any());
    }

    @Test void staleTerminalDuplicateIsArchivedAndReplaced() {
        var stale = new HostCredential(); stale.setId(2L); stale.setIp("example.com");
        stale.setProvisionStatus("INTERRUPTED_UNKNOWN");
        when(credentials.findByIpIgnoreCaseAndSshPortAndArchivedAtIsNull("example.com", 22)).thenReturn(List.of(stale));
        when(credentials.save(any())).thenAnswer(call -> {
            HostCredential c = call.getArgument(0);
            if (c.getId() == null) c.setId(4L);
            return c;
        });
        var result = service.provision(request());
        assertThat(result.getProvisionStatus()).isEqualTo("SAVED");
        assertThat(stale.getArchivedAt()).isNotNull();
        verify(credentials, times(2)).save(any());
    }
    @Test void takeoverRequiresMatchingHostConfirmationAndQueuesTakeover() {
        var c = new HostCredential(); c.setId(9L); c.setIp("10.0.0.9");
        when(credentials.findById(9L)).thenReturn(java.util.Optional.of(c));
        var attempts = (com.easyshell.server.service.provision.HostProvisionAttempts)
                ReflectionTestUtils.getField(service, "attempts");
        when(attempts.metadata(9L)).thenReturn(java.util.Map.of());
        when(attempts.linkedAgentId(9L)).thenReturn(null);

        assertThatThrownBy(() -> service.takeover(9L, "10.0.0.10")).hasMessage("CONFIRMATION_TARGET_CHANGED");
        verify(attempts, never()).queue(anyLong(), anyString());

        assertThat(service.takeover(9L, " 10.0.0.9 ").getId()).isEqualTo(9L);
        verify(attempts).queue(9L, "TAKEOVER");
    }

    @Test void archivedTargetDoesNotBlockANewRecord() {
        when(credentials.findByIpIgnoreCaseAndSshPortAndArchivedAtIsNull("example.com", 22)).thenReturn(List.of());
        when(credentials.save(any())).thenAnswer(call -> { HostCredential c=call.getArgument(0);c.setId(3L);return c; });
        var result = service.provision(request());
        assertThat(result.getProvisionStatus()).isEqualTo("SAVED");
        verify(credentials).save(any());
    }

    @Test void legacyRawDiagnosticsAndUnverifiedIdentityAreNotMetadata() {
        var c = new HostCredential(); c.setAgentId("stale-agent"); c.setProvisionLog("private-key-content");
        c.setErrorMessage("remote-secret"); c.setProvisionStatus("STARTING");
        c.setId(8L);
        when(credentials.findById(8L)).thenReturn(Optional.of(c));
        var result = service.getById(8L);
        assertThat(result.getAgentId()).isNull(); assertThat(result.getProvisionLog()).isEmpty();
        assertThat(result.getErrorMessage()).isNull();
    }

    @Test void credentialAgentLinkComesFromLatestManagedInstallationNotStaleCredentialFieldOrIp() {
        var c = new HostCredential(); c.setId(5L); c.setIp("10.0.0.5"); c.setAgentId("stale-agent");
        c.setProvisionStatus("SUCCESS");
        when(credentials.findById(5L)).thenReturn(Optional.of(c));
        var attempts = (com.easyshell.server.service.provision.HostProvisionAttempts)
                ReflectionTestUtils.getField(service, "attempts");
        when(attempts.metadata(5L)).thenReturn(java.util.Map.of());
        when(attempts.linkedAgentId(5L)).thenReturn("ag_live");

        var result = service.getById(5L);

        assertThat(result.getAgentId()).isEqualTo("ag_live");
        verify(attempts).linkedAgentId(5L);
    }
    @Test void csvHandlesQuotedFieldsAndReturnsOnlySafeRowErrors() {
        var result = HostCsvImport.read(csv("ip,ssh_port,ssh_username,ssh_password,host_name\n"
                + "example.com,22,root,\"comma,password\",\"a,b\"\n"
                + "other.example,bad-secret-port,root,secret,other\n"), request -> {
            assertThat(request.getDeployNow()).isFalse();
            assertThat(request.getSshPassword()).isEqualTo("comma,password");
            assertThat(request.getHostName()).isEqualTo("a,b");
            return com.easyshell.server.model.vo.HostCredentialVO.builder().provisionStatus("SAVED").build();
        });
        assertThat(result.saved()).hasSize(1);
        assertThat(result.errors()).containsExactly(new com.easyshell.server.model.vo.HostImportResult.RowError(3, "INVALID_SSH_PORT"));
        assertThat(result.toString()).doesNotContain("password", "secret");
    }
    @Test void malformedAndOversizeCsvNeverSaves() {
        var saves = new java.util.concurrent.atomic.AtomicInteger();
        assertThatThrownBy(() -> HostCsvImport.read(csv("ip,ssh_port,ssh_username,ssh_password,host_name\n\"unfinished"),
                r -> { saves.incrementAndGet(); return null; })).hasMessage("INVALID_CSV_QUOTING");
        assertThatThrownBy(() -> HostCsvImport.read(new ByteArrayInputStream(new byte[1024 * 1024 + 1]),
                r -> { saves.incrementAndGet(); return null; })).hasMessage("CSV_TOO_LARGE");
        assertThat(saves.get()).isZero();
    }
    private ByteArrayInputStream csv(String input) { return new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)); }
}
