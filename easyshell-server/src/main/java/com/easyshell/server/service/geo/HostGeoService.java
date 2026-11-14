package com.easyshell.server.service.geo;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.HostGeoVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

@Service
public class HostGeoService {
    private final LiteUserAccess users;
    private final HostAclService hosts;
    private final AgentRepository agents;
    private final OfflineGeoIpProvider provider;

    public HostGeoService(LiteUserAccess users, HostAclService hosts, AgentRepository agents,
                          OfflineGeoIpProvider provider) {
        this.users = users;
        this.hosts = hosts;
        this.agents = agents;
        this.provider = provider;
    }

    public HostGeoVO read(String agentId, Authentication authentication) {
        var user = users.requireActive(authentication);
        if (agentId == null || agentId.isBlank() || agentId.length() > 64) {
            throw new BusinessException(400, "Invalid host ID");
        }
        if (!hosts.allowed(user.getId(), agentId, HostAclService.Permission.VIEW)) {
            throw new BusinessException(403, "Host read unavailable");
        }
        Agent agent = agents.findById(agentId)
                .orElseThrow(() -> new BusinessException(404, "Host unavailable"));
        if (!agentId.equals(agent.getId())) throw new BusinessException(409, "Host identity mismatch");

        // Keep selection aligned with host display; never substitute a proxy peer for the host.
        boolean reported = agent.getReportedIp() != null && !agent.getReportedIp().isBlank();
        String address = reported ? agent.getReportedIp() : agent.getIp();
        String addressSource = reported
                ? ("agent_report".equals(agent.getIpSource()) ? "agent_report"
                    : "legacy".equals(agent.getIpSource()) ? "legacy" : "unknown")
                : (address == null || address.isBlank() ? "unknown" : "legacy");
        String scope = IpLiteralClassifier.classify(address);
        String reason = switch (scope) {
            case "unknown" -> "NO_ADDRESS";
            case "invalid" -> "INVALID_ADDRESS";
            case "public" -> provider.available() ? "UNTRUSTED_ADDRESS" : "NO_OFFLINE_DATABASE";
            default -> "NON_PUBLIC_ADDRESS";
        };
        // Neither self-report nor an observed connection proves a trusted public host address.
        // Until a proof mechanism exists, even a configured provider must not be queried.
        return new HostGeoVO(agentId, addressSource, scope, null, null, null,
                "unknown", null, null, reason);
    }
}
