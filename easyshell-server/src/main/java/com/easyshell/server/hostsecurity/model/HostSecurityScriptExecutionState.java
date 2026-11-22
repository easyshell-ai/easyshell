package com.easyshell.server.hostsecurity.model;

/** Execution lifecycle of one frozen script attempt. UNKNOWN is terminal and never retried. */
public enum HostSecurityScriptExecutionState {
    PREPARED,
    DISPATCHED,
    UNKNOWN,
    COMPLETED,
    FAILED
}
