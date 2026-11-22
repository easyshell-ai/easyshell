package com.easyshell.server.hostsecurity.model.vo;

import java.util.List;

public record HostSecurityScriptAttemptPageVO(
        List<HostSecurityScriptAttemptVO> items,
        int page,
        int size,
        long total,
        int totalPages) {
}
