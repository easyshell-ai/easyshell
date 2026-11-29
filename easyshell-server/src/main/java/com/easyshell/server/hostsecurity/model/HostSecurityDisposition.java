package com.easyshell.server.hostsecurity.model;

import java.util.Set;

/**
 * Finding disposition. REOPENED is the explicit recurrence state; NEEDS_REVIEW covers
 * evidence that requires a human look. OPEN/ACKNOWLEDGED/NEEDS_REVIEW/REOPENED are the
 * unresolved buckets in the dashboard summary.
 */
public enum HostSecurityDisposition {
    OPEN,
    ACKNOWLEDGED,
    ACCEPTED,
    FALSE_POSITIVE,
    RESOLVED,
    REOPENED,
    NEEDS_REVIEW;

    public static final Set<HostSecurityDisposition> UNRESOLVED =
            Set.of(OPEN, ACKNOWLEDGED, REOPENED, NEEDS_REVIEW);

    public boolean unresolved() {
        return UNRESOLVED.contains(this);
    }
}
