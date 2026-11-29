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

/** Runnable H2 wiring/rollback evidence, not a substitute for MySQL lock tests. */
class AgentIdentityEnrollmentDatabaseTest {
    @Test void explicitEnrollmentProofRecoveryReplayExpiryAndNoLegacyDowngrade() throws Exception {
        String url = "jdbc:h2:mem:identity_product_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url, "sa", "").load().migrate();
        var ds = new DriverManagerDataSource(url, "sa", "");
        var jdbc = new JdbcTemplate(ds); var manager = new DataSourceTransactionManager(ds);
        var tx = new TransactionTemplate(manager);
        var agents = mock(AgentRepository.class); Agent agent = new Agent(); agent.setId("host");
        when(agents.findById("host")).thenReturn(Optional.of(agent));
        var identity = new HostIdentityService(jdbc, agents);
        var tokens = new AgentEnrollmentTokenService(new AgentEnrollmentTokenRepository(jdbc));
        var keys = new AgentBoundKeyService(jdbc, tokens);
        var jwt = mock(JwtUtils.class); when(jwt.generateBoundAgentToken("host", 7)).thenReturn("BOUND_JWT");
        var credentials = new AgentBoundCredentialService(keys, jwt, manager);
        var users = mock(UserRepository.class); User user = new User(); user.setId(1L); user.setUsername("human"); user.setStatus(1);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        var audit = mock(AuditLogService.class);
        var service = new AgentIdentityEnrollmentService(identity, agents, new LiteUserAccess(users), tokens, keys, credentials, audit, jdbc);
        jdbc.update("INSERT INTO host_identity (agent_id, generation, active) VALUES ('host', 7, 1)");
        var auth = new UsernamePasswordAuthenticationToken(1L, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        Enrollment enroll = new Enrollment(); enroll.generation = 7; enroll.confirm = true;
        doThrow(new IllegalStateException("audit down")).when(audit).logSync(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        assertThrows(IllegalStateException.class, () -> tx.execute(s -> service.enroll("host", enroll, auth, "peer")));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token", Integer.class));
        reset(audit);
        var issued = tx.execute(s -> service.enroll("host", enroll, auth, "peer"));
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair wrong = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Bind bind = new Bind(); bind.agentId = "host"; bind.generation = 7; bind.enrollmentToken = issued.enrollmentToken;
        bind.publicKey = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        byte[] input = AgentBoundKeyService.bindingSigningInput("host", 7, bind.enrollmentToken, pair.getPublic().getEncoded());
        bind.signature = sign(wrong, input);
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(s -> service.bind(bind)));
        bind.signature = sign(pair, input);
        tx.executeWithoutResult(s -> service.bind(bind));
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(s -> service.bind(bind)));
        assertThrows(RuntimeException.class, () -> tx.execute(s -> service.enroll("host", enroll, auth, "peer")));
        var validator = new AgentCredentialGenerationValidator(jwt, jdbc);
        assertFalse(validator.permitsLegacy("host"));
        Proof proof = new Proof(); proof.agentId = "host"; proof.generation = 7;
        proof.challenge = tx.execute(s -> service.challenge(proof)).challenge();
        byte[] proofInput = AgentBoundKeyService.signingInput("host", 7, proof.challenge);
        proof.signature = sign(wrong, proofInput);
        assertThrows(RuntimeException.class, () -> service.authenticate(proof, "peer"));
        proof.signature = sign(pair, proofInput); proof.generation = 8;
        assertThrows(RuntimeException.class, () -> service.authenticate(proof, "peer"));
        proof.generation = 7;
        assertNotNull(service.authenticate(proof, "peer"));
        assertThrows(RuntimeException.class, () -> service.authenticate(proof, "peer"));
        proof.challenge = tx.execute(s -> service.challenge(proof)).challenge();
        proof.signature = sign(pair, AgentBoundKeyService.signingInput("host", 7, proof.challenge));
        jdbc.update("UPDATE agent_key_challenge SET expires_at = CURRENT_TIMESTAMP - INTERVAL '1' SECOND WHERE consumed_at IS NULL");
        assertThrows(RuntimeException.class, () -> service.authenticate(proof, "peer"));
        assertEquals(7L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id = 'host'", Long.class));
        var limits = new AgentIdentityRateLimit(jdbc, manager);
        for (int i = 0; i < 30; i++) limits.acquire("host", "peer");
        assertThrows(RuntimeException.class, () -> limits.acquire("host", "peer"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM agent_identity_rate_limit", Integer.class));
    }
    private static String sign(KeyPair pair, byte[] input) throws Exception {
        Signature signature = Signature.getInstance("Ed25519"); signature.initSign(pair.getPrivate()); signature.update(input);
        return Base64.getEncoder().encodeToString(signature.sign());
    }
}
