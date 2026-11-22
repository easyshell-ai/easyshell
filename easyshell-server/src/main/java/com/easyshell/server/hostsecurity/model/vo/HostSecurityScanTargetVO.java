package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;

import java.time.LocalDateTime;

public record HostSecurityScanTargetVO(
        String agentId,
        Long generation,
        HostSecurityScanTargetState state,
        String lastTaskId,
        LocalDateTime lastSeenAt) {

    public static HostSecurityScanTargetVO from(HostSecurityScanTarget target) {
        return new HostSecurityScanTargetVO(target.getId().getAgentId(), target.getId().getGeneration(),
                target.getState(), target.getLastTaskId(), target.getLastSeenAt());
    }
}
