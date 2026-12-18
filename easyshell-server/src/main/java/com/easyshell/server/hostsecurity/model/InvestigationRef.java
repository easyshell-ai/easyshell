package com.easyshell.server.hostsecurity.model;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;

import java.util.Objects;

/** Immutable identity across attempts. The active slot, run, status and edit version can all change. */
public record InvestigationRef(long scanId, long actorId, HostSecurityScanType type, Long taskId, String occurrenceId) {
    public InvestigationRef {
        if (scanId <= 0 || actorId <= 0 || type == null
                || (type == HostSecurityScanType.SCHEDULED
                    ? taskId == null || taskId <= 0 || occurrenceId == null || occurrenceId.isBlank()
                    : taskId != null || occurrenceId != null)) {
            throw new IllegalArgumentException("Invalid investigation reference");
        }
    }

    public boolean matches(HostSecurityScan scan) {
        return Objects.equals(scanId, scan.getId()) && Objects.equals(actorId, scan.getActorUserId())
                && type == scan.getScanType() && Objects.equals(taskId, scan.getScheduledTaskId())
                && Objects.equals(occurrenceId, scan.getOccurrenceId());
    }
}
