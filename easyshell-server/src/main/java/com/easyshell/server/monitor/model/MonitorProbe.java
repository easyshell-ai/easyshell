package com.easyshell.server.monitor.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "monitor_probe", indexes = {
        @Index(name = "idx_monitor_probe_due", columnList = "enabled,next_run_at"),
        @Index(name = "idx_monitor_probe_created", columnList = "created_at")
})
public class MonitorProbe {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(nullable = false, length = 16)
    private String kind;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(nullable = false, length = 512)
    private String target;

    @Lob
    @Column(name = "config_json", columnDefinition = "MEDIUMTEXT")
    private String configJson;

    @Column(name = "interval_seconds", nullable = false)
    private int intervalSeconds;

    @Column(name = "timeout_seconds", nullable = false)
    private int timeoutSeconds;

    @Column(name = "next_run_at")
    private LocalDateTime nextRunAt;

    @Column(name = "last_run_at")
    private LocalDateTime lastRunAt;

    @Column(name = "last_status", length = 24)
    private String lastStatus;

    @Column(name = "target_agent_id", length = 64)
    private String targetAgentId;

    @Column(name = "target_generation")
    private Long targetGeneration;

    @Lob
    @Column(name = "script_content", columnDefinition = "MEDIUMTEXT")
    private String scriptContent;

    @Lob
    @Column(name = "result_contract_json", columnDefinition = "MEDIUMTEXT")
    private String resultContractJson;

    @Lob
    @Column(name = "alert_json", columnDefinition = "MEDIUMTEXT")
    private String alertJson;

    @Column(name = "alert_state", length = 16)
    private String alertState;

    @Column(name = "retention_enabled", nullable = false)
    private boolean retentionEnabled;

    @Column(name = "retention_days", nullable = false)
    private int retentionDays = 7;

    @Column(nullable = false)
    private boolean managed;

    @Column(name = "collection_revision", nullable = false)
    private long collectionRevision = 1;

    @Column(name = "trigger_mode", insertable = false, updatable = false)
    private String triggerMode = "LEGACY";

    @Column(name = "retired_at")
    private LocalDateTime retiredAt;

    @Column(name = "created_by", nullable = false)
    private Long createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Version
    @Column(nullable = false)
    private Long version;

    @PrePersist
    void created() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void updated() {
        updatedAt = LocalDateTime.now();
    }
}
