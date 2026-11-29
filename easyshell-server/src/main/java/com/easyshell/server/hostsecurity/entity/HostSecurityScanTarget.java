package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** One frozen host generation in a scan. The identity fields are part of the primary key. */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "host_security_scan_target",
        uniqueConstraints = @UniqueConstraint(name = "uk_hs_scan_target_agent",
                columnNames = {"scan_id", "agent_id"}),
        indexes = @Index(name = "idx_hs_scan_target_identity",
                columnList = "agent_id,generation,scan_id"))
public class HostSecurityScanTarget {

    @EmbeddedId
    private HostSecurityScanTargetId id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private HostSecurityScanTargetState state = HostSecurityScanTargetState.PENDING;

    @Column(name = "last_task_id", length = 64)
    private String lastTaskId;

    @Column(name = "last_seen_at")
    private LocalDateTime lastSeenAt;

    public HostSecurityScanTarget(Long scanId, String agentId, long generation) {
        this.id = new HostSecurityScanTargetId(scanId, agentId, generation);
    }
}
