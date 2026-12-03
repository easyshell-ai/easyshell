package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentIdentityRequests.*;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.AgentRegisterVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.LiteUserAccess;
import java.time.Instant;
import java.util.Base64;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Explicit human enrollment; IPs, model output and legacy credentials grant no binding authority. */
@Service
public class AgentIdentityEnrollmentService {
    private final HostIdentityService identities;
    private final AgentRepository agents;
    private final LiteUserAccess users;
    private final AgentEnrollmentTokenService tokens;
    private final AgentBoundKeyService keys;
    private final AgentBoundCredentialService credentials;
    private final AuditLogService audit;
    private final JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired
    private AgentBootstrapService bootstrap;
    @org.springframework.beans.factory.annotation.Autowired
    private HostAclService hostAcl;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.provision.RegistrationPostProcessService registrationPostProcess;
    public AgentIdentityEnrollmentService(HostIdentityService identities, AgentRepository agents,
            LiteUserAccess users, AgentEnrollmentTokenService tokens, AgentBoundKeyService keys,
            AgentBoundCredentialService credentials, AuditLogService audit, JdbcTemplate jdbc) {
        this.identities = identities; this.agents = agents; this.users = users; this.tokens = tokens;
        this.keys = keys; this.credentials = credentials; this.audit = audit; this.jdbc = jdbc;
    }
    @Transactional
    public EnrollmentResult enroll(String agentId, Enrollment request, Authentication auth, String peer) {
        var actor = users.requireActive(auth);
        if (!request.confirm) throw new BusinessException(400, "Explicit enrollment confirmation required");
        requireTarget(agentId, request.generation);
        if (hasAnyKey(agentId)) throw new BusinessException(409, "Bound identity is immutable; use proof authentication");
        Instant expires = Instant.now().plusSeconds(300);
        String token = tokens.issue(agentId, request.generation, actor.getId(), expires);
        audit.logSync(actor.getId(), actor.getUsername(), "AGENT_IDENTITY_ENROLLMENT", "agent", agentId,
                "generation=" + request.generation, peer, "success");
        return new EnrollmentResult(agentId, request.generation, token, expires);
    }
    @Transactional
    public void bind(Bind request) {
        requireTarget(request.agentId, request.generation);
        if (!jdbc.query("SELECT agent_id FROM agent_bound_key WHERE agent_id=? AND generation=?",
                (rs, row) -> rs.getString(1), request.agentId, request.generation).isEmpty()) {
            throw new BusinessException(409, "Bound identity is immutable");
        }
        if (!keys.bind(request.agentId, request.generation, request.enrollmentToken,
                decode(request.publicKey, 44), decode(request.signature, 64))) {
            throw new BusinessException(401, "Invalid agent binding proof");
        }
    }
    @Transactional
    public ChallengeResult challenge(Target request) {
        requireTarget(request.agentId, request.generation);
        Instant expires = Instant.now().plusSeconds(60);
        try { return new ChallengeResult(keys.challenge(request.agentId, request.generation, expires), expires); }
        catch (IllegalArgumentException e) { throw new BusinessException(401, "Invalid agent identity"); }
        catch (IllegalStateException e) { throw new BusinessException(429, "Challenge budget exhausted"); }
    }
    public AgentRegisterVO authenticate(Proof request, String peer) {
        // Credential primitive owns REQUIRES_NEW: consumption + metadata + JWT signing commit together.
        Agent[] result = new Agent[1];
        try {
            String token = credentials.issue(request.agentId, request.generation, request.challenge,
                    decode(request.signature, 64), () -> {
                        Agent agent = requireTarget(request.agentId, request.generation);
                        Metadata metadata = request.metadata;
                        if (metadata != null) {
                            agent.setHostname(metadata.hostname); agent.setReportedIp(metadata.ip);
                            agent.setIp(metadata.ip); agent.setConnectionIp(peer); agent.setIpSource("agent_report");
                            agent.setOs(metadata.os); agent.setArch(metadata.arch); agent.setKernel(metadata.kernel);
                            agent.setCpuModel(metadata.cpuModel); agent.setCpuCores(metadata.cpuCores);
                            agent.setMemTotal(metadata.memTotal); agent.setAgentVersion(metadata.agentVersion);
                            Instant receivedAt = Instant.now();
                            agent.setStatus(1);
                            agent.observeHeartbeat(receivedAt);
                            agent.observeRegistration(receivedAt);
                            agents.saveAndFlush(agent);
                            if (registrationPostProcess != null) {
                                registrationPostProcess.enqueue(request.agentId, request.generation,
                                        metadata.installationProof, metadata.reconnectProof);
                            }
                        }
                        if (bootstrap != null) bootstrap.acceptAuthenticatedReconnect(request.agentId, request.generation,
                                "bound", metadata == null ? null : metadata.reconnectProof);
                        result[0] = agent;
                    });
            return new AgentRegisterVO(result[0], token);
        } catch (IllegalArgumentException e) { throw new BusinessException(401, "Invalid agent proof"); }
    }

    /**
     * Offline-host recovery for a lost or expired bound key. This is deliberately narrower
     * than enrollment: the host must already have a live identity, it must be offline, and
     * the caller must explicitly confirm that the old key is being invalidated.
     */
    public RecoveryResult recover(String agentId, Recovery request, Authentication auth, String peer) {
        var actor = users.requireActive(auth);
        if (request == null || !request.confirm) {
            throw new BusinessException(400, "Explicit identity recovery confirmation required");
        }
        if (agentId == null || !agentId.matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw new BusinessException(400, "Invalid agent identity");
        }
        if (!hostAcl.canAccess(actor.getId(), agentId)) throw new BusinessException(404, "Agent not found");
        return bootstrap.createRecoveryEnrollment(agentId, actor.getId(), actor.getUsername());
    }

    private Agent requireTarget(String agentId, long generation) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9_.:-]{1,64}") || generation <= 0)
            throw new BusinessException(400, "Invalid agent identity");
        var identity = identities.lock(agentId);
        if (!identity.active() || identity.generation() != generation)
            throw new BusinessException(409, "Agent identity is not current");
        Agent agent = agents.findById(agentId).orElseThrow(() -> new BusinessException(404, "Agent not found"));
        if (!agentId.equals(agent.getId())) throw new BusinessException(409, "Agent identity does not match");
        return agent;
    }
    private boolean hasAnyKey(String agentId) {
        return !jdbc.query("SELECT agent_id FROM agent_bound_key WHERE agent_id = ? LIMIT 1",
                (rs, n) -> rs.getString(1), agentId).isEmpty();
    }
    private static byte[] decode(String value, int length) {
        if (value == null || value.length() > 88) throw new BusinessException(400, "Invalid key encoding");
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            if (decoded.length != length || !Base64.getEncoder().encodeToString(decoded).equals(value))
                throw new IllegalArgumentException();
            return decoded;
        } catch (IllegalArgumentException e) { throw new BusinessException(400, "Invalid key encoding"); }
    }
    // Secret responses intentionally avoid generated toString implementations.
    public static final class EnrollmentResult {
        public final String agentId; public final long generation; public final String enrollmentToken; public final Instant expiresAt;
        EnrollmentResult(String id, long gen, String token, Instant expires) {
            agentId = id; generation = gen; enrollmentToken = token; expiresAt = expires;
        }
    }
    public static final class RecoveryResult {
        public final String agentId; public final long generation; public final String enrollmentToken; public final Instant expiresAt;
        RecoveryResult(String id, long gen, String token, Instant expires) {
            agentId = id; generation = gen; enrollmentToken = token; expiresAt = expires;
        }
    }
    public record ChallengeResult(String challenge, Instant expiresAt) { }
}
