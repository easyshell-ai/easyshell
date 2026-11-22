package com.easyshell.server.hostsecurity.model.vo;

import java.util.List;

/** Page envelope used by the finding list; mirrors the repository page without internal fields. */
public record HostSecurityFindingPageVO(
        List<HostSecurityFindingSummaryVO> items,
        int page,
        int size,
        long total,
        int totalPages) {
}
