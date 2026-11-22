package com.easyshell.server.hostsecurity.model.vo;

/**
 * Fetched material only. The caller must review and create an immutable version before any
 * preview or execution; this response never carries a version id or attempt id.
 */
public record HostSecurityScriptFetchVO(
        String content,
        String sourceUrl,
        boolean truncated) {
}
