package com.easyshell.server.hostsecurity.model.vo;

/** Compact host identity projection for scan list rows. */
public record HostSecurityScanTargetBriefVO(
        String agentId,
        String hostname,
        String ip,
        Boolean online) {
}
