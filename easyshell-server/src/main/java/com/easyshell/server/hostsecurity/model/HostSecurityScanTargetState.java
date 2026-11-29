package com.easyshell.server.hostsecurity.model;

/** H-1 creates targets frozen at PENDING; later lanes update execution coverage. */
public enum HostSecurityScanTargetState {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    WAITING,
    CANCELLED,
    PARTIAL
}
