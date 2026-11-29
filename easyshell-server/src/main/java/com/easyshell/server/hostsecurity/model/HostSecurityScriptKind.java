package com.easyshell.server.hostsecurity.model;

/** Verification scripts may drive disposition; remediation scripts only record their outcome. */
public enum HostSecurityScriptKind {
    VERIFY,
    REMEDIATE
}
