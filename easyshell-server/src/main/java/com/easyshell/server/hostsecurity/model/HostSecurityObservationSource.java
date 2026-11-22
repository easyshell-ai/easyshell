package com.easyshell.server.hostsecurity.model;

/** Server-assigned provenance; AI/model text cannot choose an execution source. */
public enum HostSecurityObservationSource {
    AI,
    VERIFY,
    USER,
    SYSTEM
}
