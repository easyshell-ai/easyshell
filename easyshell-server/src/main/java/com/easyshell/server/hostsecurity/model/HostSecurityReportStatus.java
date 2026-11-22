package com.easyshell.server.hostsecurity.model;

/** Lifecycle of one immutable report snapshot. Only READY rows have a downloadable PDF. */
public enum HostSecurityReportStatus {
    PENDING,
    RENDERING,
    READY,
    FAILED,
    UNKNOWN
}
