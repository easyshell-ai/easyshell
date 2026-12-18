package com.easyshell.server.service.impl;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.dto.AgentRegisterRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.MetricSnapshot;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.service.AgentService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.RegistrationAuthority;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class AgentServiceImpl implements AgentService {

    private final AgentRepository agentRepository;
    private final MetricSnapshotRepository metricSnapshotRepository;
    private final HostIdentityService hostIdentityService;
    private final AgentCredentialGenerationValidator credentialValidator;
    private final com.easyshell.server.service.AgentCredentialGate credentialGate;
    private final com.easyshell.server.service.AuditLogService auditLogService;
    private final com.easyshell.server.service.AgentRuntimeService runtimeService;

    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.AgentBootstrapService bootstrap;

    /** Bounded by host count; prevents one metric row per heartbeat on a 30s cadence. */
    private final ConcurrentHashMap<String, LocalDateTime> lastSnapshot = new ConcurrentHashMap<>();

    @Override
    @Transactional
    public AgentService.Registration register(AgentRegisterRequest request, String remoteIp,
                                              RegistrationAuthority authority) {
        if (authority == null) {
            throw new BusinessException(401, "Registration authority required");
        }
        if (!authority.isUser() && request.getReactivate() != null) {
            throw new BusinessException(400, "reactivate is only allowed for an authenticated user");
        }

        HostIdentityService.Identity identity = hostIdentityService.lock(request.getAgentId());
        requireExactId(request.getAgentId(), identity.agentId());
        // Binding and retirement acquire this same row lock. Keep the downgrade check and
        // registration in one transaction, including when bootstrapping with a shared secret.
        if (!credentialValidator.permitsLegacyLocked(request.getAgentId())) {
            throw new BusinessException(403, "Bound agent identity cannot register with legacy credentials");
        }
        if (bootstrap != null && authority.kind() == RegistrationAuthority.Kind.REGISTER_SECRET) {
            bootstrap.rejectSharedSecretAfterRotation(request.getAgentId(), identity.generation());
        }

        boolean retired = hostIdentityService.retired(identity);
        if (retired && (!authority.isUser() || !Boolean.TRUE.equals(request.getReactivate()))) {
            throw new BusinessException(409, "Host was deleted; reauthorize it from the console");
        }
        Agent agent = agentRepository.findById(request.getAgentId()).orElse(null);
        if (agent != null) requireExactId(identity.agentId(), agent.getId());
        if (retired) {
            auditLogService.logSync(authority.userId(), authority.username(), "AGENT_REACTIVATE",
                    "agent", request.getAgentId(), "Retired host identity reactivated", null, "success");
        }

        HostIdentityService.Identity activated = hostIdentityService.activate(identity);

        if (agent == null) {
            agent = new Agent();
            agent.setId(request.getAgentId());
            log.info("New agent registered: {} ({})", request.getAgentId(), request.getHostname());
        } else {
            log.info("Agent re-registered: {} ({})", request.getAgentId(), request.getHostname());
        }

        agent.setHostname(request.getHostname());
        agent.setReportedIp(request.getIp());
        agent.setConnectionIp(remoteIp);
        agent.setIp(request.getIp());
        agent.setIpSource("agent_report");
        agent.setOs(request.getOs());
        agent.setArch(request.getArch());
        agent.setKernel(request.getKernel());
        agent.setCpuModel(request.getCpuModel());
        agent.setCpuCores(request.getCpuCores());
        agent.setMemTotal(request.getMemTotal());
        agent.setAgentVersion(request.getAgentVersion());
        agent.setStatus(1);
        Instant receivedAt = Instant.now();
        agent.observeRegistration(receivedAt);
        agent.observeHeartbeat(receivedAt);

        return new AgentService.Registration(agentRepository.save(agent), activated.generation());
    }

    private static void requireExactId(String requested, String stored) {
        if (!requested.equals(stored)) throw BusinessException.coded(409, "AGENT_IDENTITY_CHANGED");
    }

    @Override
    @Transactional
    public HeartbeatObservation heartbeat(AgentHeartbeatRequest request, String remoteIp,
                                          com.easyshell.server.security.AgentCredentialContext credential) {
        if (credential == null || !credential.agentId().equals(request.getAgentId())) {
            throw new BusinessException(403, "Agent token does not match agentId");
        }
        Instant received = Instant.now().truncatedTo(ChronoUnit.MICROS);
        LocalDateTime observedAt = StorageTime.encode(received);
        var identity = credentialGate.lockCurrent(credential);
        Agent agent = agentRepository.findById(request.getAgentId())
                .orElseThrow(() -> new BusinessException(404, "Agent not found: " + request.getAgentId()));
        requireExactId(credential.agentId(), agent.getId());

        agent.setStatus(1);
        agent.setConnectionIp(remoteIp);
        agent.observeHeartbeat(received);
        boolean captured = AgentHeartbeatSample.capture(agent, identity, request, observedAt);
        var runtime = request.getRuntime();
        runtimeService.record(agent, runtime, identity == null ? null : identity.generation());

        agentRepository.save(agent);

        LocalDateTime now = observedAt;
        LocalDateTime previous = lastSnapshot.get(request.getAgentId());
        if (previous == null || Duration.between(previous, now).getSeconds() >= 60) {
            MetricSnapshot snapshot = new MetricSnapshot();
            snapshot.setAgentId(request.getAgentId());
            snapshot.setCpuUsage(captured ? agent.getCpuUsage() : null);
            snapshot.setMemUsage(captured ? agent.getMemUsage() : null);
            snapshot.setDiskUsage(captured ? agent.getDiskUsage() : null);
            snapshot.setRecordedAt(captured ? agent.getMetricSampledAt() : observedAt);
            metricSnapshotRepository.save(snapshot);
            lastSnapshot.put(request.getAgentId(), now);
            if (lastSnapshot.size() > 10_000) lastSnapshot.entrySet().removeIf(e -> e.getValue().isBefore(now.minusDays(1)));
        }
        return runtime == null || identity == null ? null : new HeartbeatObservation(identity.generation(),
                observedAt, runtime.getHostUptimeSeconds(), runtime.getUptimeSeconds());
    }

    @Override
    public Optional<Agent> findById(String agentId) {
        return agentRepository.findById(agentId);
    }

    @Override
    public List<Agent> findAll() {
        return agentRepository.findAll();
    }

    @Override
    public long countOnline() {
        return agentRepository.countByStatus(1);
    }

    @Override
    public long countTotal() {
        return agentRepository.count();
    }
}
