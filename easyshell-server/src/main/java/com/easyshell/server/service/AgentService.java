package com.easyshell.server.service;

import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.dto.AgentRegisterRequest;
import com.easyshell.server.model.entity.Agent;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface AgentService {

    record Registration(Agent agent, long generation) { }
    record HeartbeatObservation(long generation, LocalDateTime observedAt, Long hostUptimeSeconds,
                                Long processUptimeSeconds) { }

    Registration register(AgentRegisterRequest request, String remoteIp, RegistrationAuthority authority);

    HeartbeatObservation heartbeat(AgentHeartbeatRequest request, String remoteIp,
                                   com.easyshell.server.security.AgentCredentialContext credential);

    Optional<Agent> findById(String agentId);

    List<Agent> findAll();

    long countOnline();

    long countTotal();
}
