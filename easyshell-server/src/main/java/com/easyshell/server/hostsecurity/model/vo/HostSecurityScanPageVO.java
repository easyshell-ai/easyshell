package com.easyshell.server.hostsecurity.model.vo;

import java.util.List;

/** Page envelope for the scan list; mirrors the finding page shape. */
public record HostSecurityScanPageVO(
        List<HostSecurityScanSummaryVO> items,
        int page,
        int size,
        long total,
        int totalPages) {
}
