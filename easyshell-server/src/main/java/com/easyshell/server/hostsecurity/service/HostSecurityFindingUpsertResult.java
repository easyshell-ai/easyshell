package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;

/** A replay returns the prior observation without creating another edit or script version. */
public record HostSecurityFindingUpsertResult(HostSecurityFinding finding, Long observationId,
                                             boolean created, boolean replayed) {
    public HostSecurityFindingUpsertResult(HostSecurityFinding finding, Long observationId, boolean created) {
        this(finding, observationId, created, false);
    }
}
