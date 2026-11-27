package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentIdentityRequests.*;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentIdentityEnrollmentServiceTest {
    HostIdentityService identity = mock(HostIdentityService.class);
    AgentRepository agents = mock(AgentRepository.class);
    UserRepository users = mock(UserRepository.class);
    AgentEnrollmentTokenService tokens = mock(AgentEnrollmentTokenService.class);
    AgentBoundKeyService keys = mock(AgentBoundKeyService.class);
    AgentBoundCredentialService credentials = mock(AgentBoundCredentialService.class);
    AuditLogService audit = mock(AuditLogService.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AgentIdentityEnrollmentService service;
    Enrollment request;
    @BeforeEach void setup() {
        service = new AgentIdentityEnrollmentService(identity, agents, new LiteUserAccess(users), tokens, keys, credentials, audit, jdbc);
        request = new Enrollment(); request.generation = 7; request.confirm = true;
        when(identity.lock("host")).thenReturn(new HostIdentityService.Identity("host", 7, true));
        Agent agent = new Agent(); agent.setId("host");
        when(agents.findById("host")).thenReturn(Optional.of(agent));
        when(tokens.issue(eq("host"), eq(7L), anyLong(), any())).thenReturn("PRIVATE_TOKEN");
    }
    private UsernamePasswordAuthenticationToken account(long id) {
        User user = new User(); user.setId(id); user.setUsername("user" + id); user.setStatus(1);
        when(users.findById(id)).thenReturn(Optional.of(user));
        return new UsernamePasswordAuthenticationToken(id, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }
    @Test void activeAccountsShareCapabilityAndAuditNeverContainsSecret() {
        for (long id : new long[]{1, 2}) {
            var result = service.enroll("host", request, account(id), "peer");
            assertEquals("PRIVATE_TOKEN", result.enrollmentToken);
            verify(audit).logSync(id, "user" + id, "AGENT_IDENTITY_ENROLLMENT", "agent", "host", "generation=7", "peer", "success");
        }
    }
    @Test void anonymousAgentDisabledAndUnauthenticatedCannotIssue() {
        assertThrows(BusinessException.class, () -> service.enroll("host", request, null, "peer"));
        var anonymous = new AnonymousAuthenticationToken("key", "anonymous", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
        assertThrows(BusinessException.class, () -> service.enroll("host", request, anonymous, "peer"));
        var agent = new UsernamePasswordAuthenticationToken("host", null, List.of(new SimpleGrantedAuthority("ROLE_AGENT")));
        assertThrows(BusinessException.class, () -> service.enroll("host", request, agent, "peer"));
        var disabled = account(3); User user = new User(); user.setId(3L); user.setStatus(0);
        when(users.findById(3L)).thenReturn(Optional.of(user));
        assertThrows(BusinessException.class, () -> service.enroll("host", request, disabled, "peer"));
        verifyNoInteractions(tokens);
    }
    @Test void explicitConfirmationAndExactActiveGenerationRequired() {
        var auth = account(1);
        request.confirm = false;
        assertThrows(BusinessException.class, () -> service.enroll("host", request, auth, "peer"));
        request.confirm = true; request.generation = 8;
        assertThrows(BusinessException.class, () -> service.enroll("host", request, auth, "peer"));
        request.generation = 7;
        when(identity.lock("host")).thenReturn(new HostIdentityService.Identity("host", 7, false));
        assertThrows(BusinessException.class, () -> service.enroll("host", request, auth, "peer"));
        verifyNoInteractions(tokens);
    }
    @Test void auditFailureFailsIssuanceAndNoGenerationMutation() {
        var auth = account(1);
        doThrow(new IllegalStateException("audit unavailable")).when(audit).logSync(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        assertThrows(IllegalStateException.class, () -> service.enroll("host", request, auth, "peer"));
        verify(identity, never()).activate(any());
        verify(identity, never()).retire(any());
    }
    @Test void boundKeyCannotBeOverwrittenOrReenrolled() {
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<String>>any(), eq("host")))
                .thenReturn(List.of("host"));
        assertThrows(BusinessException.class, () -> service.enroll("host", request, account(1), "peer"));
        Bind bind = new Bind(); bind.agentId = "host"; bind.generation = 7;
        assertThrows(BusinessException.class, () -> service.bind(bind));
        verifyNoInteractions(tokens, keys);
    }
    @Test void metadataOnlyUpdatesAfterVerifiedProofAndNeverActivatesOrRegisters() {
        Agent agent = new Agent(); agent.setId("host");
        when(agents.findById("host")).thenReturn(Optional.of(agent));
        Proof proof = new Proof(); proof.agentId = "host"; proof.generation = 7;
        proof.challenge = "a".repeat(43); proof.signature = java.util.Base64.getEncoder().encodeToString(new byte[64]);
        proof.metadata = new Metadata(); proof.metadata.hostname = "restored"; proof.metadata.ip = "10.0.0.8";
        when(credentials.issue(eq("host"), eq(7L), eq(proof.challenge), any(byte[].class), any(Runnable.class)))
                .thenAnswer(call -> { call.getArgument(4, Runnable.class).run(); return "BOUND_JWT"; });
        assertNotNull(service.authenticate(proof, "peer"));
        assertEquals("restored", agent.getHostname()); assertEquals("10.0.0.8", agent.getReportedIp());
        verify(agents).saveAndFlush(agent); verify(identity, never()).activate(any());
        when(credentials.issue(eq("host"), eq(7L), eq(proof.challenge), any(byte[].class), any(Runnable.class)))
                .thenThrow(new IllegalArgumentException("replay"));
        assertThrows(BusinessException.class, () -> service.authenticate(proof, "peer"));
        verify(agents, times(1)).saveAndFlush(agent);
    }
    @Test void offlineRecoveryRotatesGenerationInvalidatesOldKeysAndAudits() {
        Agent agent = new Agent(); agent.setId("host"); agent.setStatus(0);
        agent.setRegisteredAt(LocalDateTime.now().minusDays(1));
        agent.setLastHeartbeat(LocalDateTime.now().minusHours(1));
        when(agents.findById("host")).thenReturn(Optional.of(agent));
        when(identity.rotate(new HostIdentityService.Identity("host", 7, true)))
                .thenReturn(new HostIdentityService.Identity("host", 8, true));
        when(tokens.issue(eq("host"), eq(8L), anyLong(), any())).thenReturn("NEW_TOKEN");
        Recovery request = new Recovery(); request.confirm = true;

        var result = service.recover("host", request, account(1), "peer");

        assertEquals("host", result.agentId);
        assertEquals(8, result.generation);
        assertEquals("NEW_TOKEN", result.enrollmentToken);
        verify(jdbc).update("DELETE FROM agent_bound_key WHERE agent_id = ?", "host");
        verify(jdbc).update("DELETE FROM agent_key_challenge WHERE agent_id = ?", "host");
        verify(tokens).issue(eq("host"), eq(8L), eq(1L), any());
        verify(audit).logSync(1L, "user1", "AGENT_IDENTITY_RECOVERY", "agent", "host",
                "generation=8", "peer", "success");
    }

    @Test void recoveryRequiresConfirmationOfflineHostAndLiveIdentity() {
        var auth = account(1);
        Recovery request = new Recovery(); request.confirm = false;
        assertThrows(BusinessException.class, () -> service.recover("host", request, auth, "peer"));

        request.confirm = true;
        Agent online = new Agent(); online.setId("host"); online.setStatus(1);
        online.setLastHeartbeat(LocalDateTime.now());
        when(agents.findById("host")).thenReturn(Optional.of(online));
        assertThrows(BusinessException.class, () -> service.recover("host", request, auth, "peer"));

        Agent offline = new Agent(); offline.setId("host"); offline.setStatus(0);
        offline.setRegisteredAt(LocalDateTime.now().minusDays(1));
        when(agents.findById("host")).thenReturn(Optional.of(offline));
        when(identity.lock("host")).thenReturn(new HostIdentityService.Identity("host", 0, false));
        assertThrows(BusinessException.class, () -> service.recover("host", request, auth, "peer"));

        verify(identity, never()).rotate(any());
        verify(tokens, never()).issue(anyString(), anyLong(), anyLong(), any());
    }

    @Test void secretDtosDoNotPrintSecretsAndValidationIsBounded() {
        Bind bind = new Bind(); bind.enrollmentToken = "PRIVATE_TOKEN";
        Proof proof = new Proof(); proof.signature = "PRIVATE_SIGNATURE";
        assertFalse(bind.toString().contains("PRIVATE_TOKEN"));
        assertFalse(proof.toString().contains("PRIVATE_SIGNATURE"));
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertFalse(validator.validate(bind).isEmpty());
            Metadata metadata = new Metadata(); metadata.hostname = "x".repeat(129); metadata.ip = "1";
            assertFalse(validator.validate(metadata).isEmpty());
        }
    }
}
