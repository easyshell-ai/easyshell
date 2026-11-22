package com.easyshell.server.hostsecurity.model.dto;

/**
 * Optional report request. Without a body the endpoint is idempotent for unchanged scan
 * content; an explicit supplement asks for a new immutable version even when content is the
 * same (for example a re-issued deliverable).
 */
public record HostSecurityReportCreateRequest(Boolean supplement) {
    public boolean supplementRequested() {
        return Boolean.TRUE.equals(supplement);
    }
}
