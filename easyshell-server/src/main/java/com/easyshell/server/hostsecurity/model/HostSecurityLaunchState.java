package com.easyshell.server.hostsecurity.model;

/**
 * Server-derived AI submission fact for an investigation.
 *
 * <ul>
 *   <li>{@link #NOT_STARTED}: only admitted in {@code host_security_scan}; proven never submitted to AI.</li>
 *   <li>{@link #SUBMITTED}: AI submission claimed/queued, awaiting execution start.</li>
 *   <li>{@link #UNKNOWN}: submission outcome unproven; must never be automatically re-dispatched.</li>
 *   <li>{@link #STARTED}: AI run started or completed.</li>
 * </ul>
 */
public enum HostSecurityLaunchState {
    NOT_STARTED,
    SUBMITTED,
    UNKNOWN,
    STARTED
}
