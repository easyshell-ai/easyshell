package com.easyshell.server.hostsecurity.model;

/** H-1 admits manual scans only; scheduled scans belong to H-3. */
public enum HostSecurityScanType {
    MANUAL,
    SCHEDULED
}
