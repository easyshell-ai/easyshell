package com.easyshell.server.hostsecurity.model;

/** Server-owned target and principal, fixed across all attempts of one generation. */
public record FindingScriptRef(long findingId, String agentId, long generation, HostSecurityScriptKind kind,
                               long actorId) {
    public FindingScriptRef {
        if (findingId <= 0 || agentId == null || agentId.isBlank() || agentId.length() > 64
                || generation <= 0 || kind == null || actorId <= 0) {
            throw new IllegalArgumentException("Invalid finding script reference");
        }
    }
}
