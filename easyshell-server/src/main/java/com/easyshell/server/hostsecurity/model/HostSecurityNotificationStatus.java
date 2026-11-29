package com.easyshell.server.hostsecurity.model;

/** Delivery fact for one security event/channel. UNKNOWN may have left the server and is never retried. */
public enum HostSecurityNotificationStatus {
    PENDING,
    DELIVERED,
    FAILED,
    UNKNOWN,
    SKIPPED
}
