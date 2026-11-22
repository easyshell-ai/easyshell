package com.easyshell.server.hostsecurity.model;

/**
 * FINDING means the script checks the whole reported issue and may resolve it. SYMPTOM means
 * only a local symptom was inspected, so a clean run can at most request human review.
 */
public enum HostSecurityScriptCoverage {
    FINDING,
    SYMPTOM
}
