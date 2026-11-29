package com.easyshell.server.hostsecurity.model.dto;

/** External reference shown with a finding. Null lists are valid (no CVE/link required). */
public record HostSecurityReference(String label, String url, String note) {
}
