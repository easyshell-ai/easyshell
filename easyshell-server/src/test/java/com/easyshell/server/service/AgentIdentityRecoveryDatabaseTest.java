package com.easyshell.server.service;

import com.easyshell.server.model.dto.AgentIdentityRequests.*;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.*;
import java.security.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Offline recovery rotates the generation and preserves the bound-only fence. */
class AgentIdentityRecoveryDatabaseTest {
    @Test void recoveryRotatesGenerationKeepsLegacyFenceAndRollsBackOnAuditFailure() throws Exception {
        String url = com.easyshell.server.support.TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var ds = new DriverManagerDataSource(url, "sa", "");
        var jdbc = new JdbcTemplate(ds);
        var manager = new DataSourceTransactionManager(ds);
        var tx = new TransactionTemplate(manager);
        var agents = mock(AgentRepository.class);
        Agent agent = new Agent(); agent.setId("host"); agent.setStatus(0);
        agent.setLastHeartbeat(java.time.LocalDateTime.now().minusHours(2));
        when(agents.findById("host")).thenReturn(Optional.of(agent));
        var identity = new HostIdentityService(jdbc, agents);
        var tokens = new AgentEnrollmentTokenService(new AgentEnrollmentTokenRepository(jdbc));
        var keys = new AgentBoundKeyService(jdbc, tokens);
        var jwt = mock(JwtUtils.class);
        when(jwt.generateBoundAgentToken("host", 8)).thenReturn("NEW_BOUND_JWT");
        var credentials = new AgentBoundCredentialService(keys, jwt, manager);
        var users = mock(UserRepository.class);
        User user = new User(); user.setId(1L); user.setUsername("human"); user.setStatus(1);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        var audit = mock(AuditLogService.class);
        var service = new AgentIdentityEnrollmentService(identity, agents, new LiteUserAccess(users), tokens,
                keys, credentials, audit, jdbc);
        var urls = mock(AgentServerUrlService.class);
        when(urls.requireForInstall()).thenReturn("https://shell.example.test");
        var bootstrap = new AgentBootstrapService(jdbc, agents, mock(HostCredentialRepository.class), identity,
                tokens, null, urls, null, audit);
        var acl = mock(HostAclService.class);
        when(acl.canAccess(1L, "host")).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "bootstrap", bootstrap);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "hostAcl", acl);
        var auth = new UsernamePasswordAuthenticationToken(1L, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));

        jdbc.update("INSERT INTO host_identity (agent_id, generation, active) VALUES ('host', 7, 1)");
        jdbc.update("INSERT INTO agent_bound_key (agent_id, generation, public_key) VALUES ('host', 7, 'old-key')");
        jdbc.update("INSERT INTO agent_key_challenge (challenge_hash, agent_id, generation, expires_at) "
                + "VALUES ('old-challenge', 'host', 7, CURRENT_TIMESTAMP)");

        Recovery request = new Recovery(); request.confirm = true;
        doThrow(new IllegalStateException("audit down")).when(audit).logSync(anyLong(), anyString(), anyString(),
                anyString(), anyString(), anyString(), isNull(), anyString());
        assertThrows(IllegalStateException.class, () -> tx.execute(s -> service.recover("host", request, auth, "peer")));
        assertEquals(7L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id = 'host'", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id = 'host'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token", Integer.class));
        reset(audit);

        var recovered = tx.execute(s -> service.recover("host", request, auth, "peer"));
        assertEquals(8, recovered.generation);
        assertEquals(8L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id = 'host'", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id = 'host'", Integer.class));
        assertFalse(new AgentCredentialGenerationValidator(null, jdbc).permitsLegacy("host"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_key_challenge WHERE agent_id = 'host'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token WHERE consumed_at IS NULL", Integer.class));
        assertEquals(8L, jdbc.queryForObject("SELECT generation FROM agent_enrollment_token", Long.class));
        verify(audit).logSync(eq(1L), eq("human"), eq("AGENT_IDENTITY_RECOVERY"), eq("agent_bootstrap_session"),
                anyString(), eq("enrollment generation=8 agent=host"), isNull(), eq("success"));

        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Bind bind = new Bind(); bind.agentId = "host"; bind.generation = 8; bind.enrollmentToken = recovered.enrollmentToken;
        bind.publicKey = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        bind.signature = sign(pair, AgentBoundKeyService.bindingSigningInput("host", 8, bind.enrollmentToken, pair.getPublic().getEncoded()));
        tx.executeWithoutResult(s -> service.bind(bind));

        Proof proof = new Proof(); proof.agentId = "host"; proof.generation = 8;
        proof.challenge = tx.execute(s -> service.challenge(proof)).challenge();
        proof.signature = sign(pair, AgentBoundKeyService.signingInput("host", 8, proof.challenge));
        assertNotNull(service.authenticate(proof, "peer"));

        Proof old = new Proof(); old.agentId = "host"; old.generation = 7;
        assertThrows(RuntimeException.class, () -> tx.execute(s -> service.challenge(old)));
    }

    private static String sign(KeyPair pair, byte[] input) throws Exception {
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(pair.getPrivate());
        signature.update(input);
        return Base64.getEncoder().encodeToString(signature.sign());
    }
}
