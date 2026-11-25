package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;

import java.time.LocalDateTime;

public record HostSecurityScanTargetVO(
        String agentId,
        String hostname,
        String ip,
        Boolean online,
        String snapshotHostname,
        String snapshotIp,
        Boolean generationCurrent,
        Long generation,
        HostSecurityScanTargetState state,
        String lastTaskId,
        LocalDateTime lastSeenAt) {

    public static HostSecurityScanTargetVO from(HostSecurityScanTarget target) {
        return from(target, null, null, null, null, null, null);
    }

    public static HostSecurityScanTargetVO from(HostSecurityScanTarget target,
                                                String hostname,
                                                String ip,
                                                Boolean online,
                                                String snapshotHostname,
                                                String snapshotIp,
                                                Boolean generationCurrent) {
        return new HostSecurityScanTargetVO(
                target.getId().getAgentId(),
                hostname,
                ip,
                online,
                snapshotHostname,
                snapshotIp,
                generationCurrent,
                target.getId().getGeneration(),
                target.getState(),
                target.getLastTaskId(),
                target.getLastSeenAt());
    }
}
