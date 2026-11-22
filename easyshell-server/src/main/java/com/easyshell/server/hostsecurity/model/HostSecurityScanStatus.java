package com.easyshell.server.hostsecurity.model;

/** Business status of a scan run. Execution wait/failure never rewrites finding state by itself. */
public enum HostSecurityScanStatus {
    PENDING,
    RUNNING,
    WAITING,
    COMPLETED,
    PARTIAL,
    FAILED,
    CANCELLED;

    public boolean terminal() {
        return this == COMPLETED || this == PARTIAL || this == FAILED || this == CANCELLED;
    }
}
