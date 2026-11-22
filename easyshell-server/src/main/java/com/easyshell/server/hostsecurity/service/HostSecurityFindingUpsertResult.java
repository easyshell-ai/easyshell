package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;

/** Result of an AI finding upsert; created is false when an existing finding was observed again. */
public record HostSecurityFindingUpsertResult(HostSecurityFinding finding, Long observationId, boolean created) {
}
