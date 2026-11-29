package com.easyshell.server.hostsecurity.model;

/**
 * PENDING: not processed yet. APPLIED: evaluated (including INCONCLUSIVE) under the model
 * revision it was prepared for. LATE: the finding revision changed before the result arrived.
 * CONFLICT: script/generation/hash no longer matches. REJECTED: the personal confirmation was
 * rejected or expired, so no result exists.
 */
public enum HostSecurityScriptApplyState {
    PENDING,
    APPLIED,
    LATE,
    CONFLICT,
    REJECTED
}
