package com.easyshell.server.hostsecurity.report;

/** Canonical snapshot bytes plus the two hashes used to prove it never changed. */
public record HostSecurityReportSnapshot(String json, String sha256, String sourceSha256) {
}
