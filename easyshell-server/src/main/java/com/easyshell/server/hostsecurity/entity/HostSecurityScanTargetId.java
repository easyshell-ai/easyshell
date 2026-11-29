package com.easyshell.server.hostsecurity.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/** Frozen target identity: the generation is resolved once at scan admission. */
@Getter
@EqualsAndHashCode
@NoArgsConstructor
@Embeddable
public class HostSecurityScanTargetId implements Serializable {

    @Column(name = "scan_id", nullable = false, updatable = false)
    private Long scanId;

    @Column(name = "agent_id", nullable = false, length = 64, updatable = false)
    private String agentId;

    @Column(name = "generation", nullable = false, updatable = false)
    private Long generation;

    public HostSecurityScanTargetId(Long scanId, String agentId, long generation) {
        this.scanId = scanId;
        this.agentId = agentId;
        this.generation = generation;
    }
}
