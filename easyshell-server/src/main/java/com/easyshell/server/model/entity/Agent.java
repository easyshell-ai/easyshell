package com.easyshell.server.model.entity;

import com.easyshell.server.common.time.StorageTime;
import jakarta.persistence.*;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.time.Instant;
import java.time.Duration;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "agent")
public class Agent extends BaseEntity {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 128)
    private String hostname;

    @Column(nullable = false, length = 64)
    private String ip;

    /** Address reported by the agent's own interface enumeration; never inferred from SSH/HTTP. */
    @Column(name = "reported_ip", length = 64)
    private String reportedIp;

    /** Network peer observed by the API (may be a proxy/loopback address). */
    @Column(name = "connection_ip", length = 64)
    private String connectionIp;

    @Column(name = "ip_source", length = 32)
    private String ipSource;

    @Column(length = 64)
    private String os;

    @Column(length = 32)
    private String arch;

    @Column(length = 128)
    private String kernel;

    @Column(name = "cpu_model", length = 128)
    private String cpuModel;

    @Column(name = "cpu_cores")
    private Integer cpuCores;

    @Column(name = "mem_total")
    private Long memTotal;

    @Column(name = "agent_version", length = 32)
    private String agentVersion;

    /**
     * 0: offline, 1: online, 2: unstable
     */
    @Column(nullable = false)
    private Integer status = 0;

    @Column(name = "last_heartbeat")
    private LocalDateTime lastHeartbeat;

    @Column(name = "last_heartbeat_epoch_ms")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private Long lastHeartbeatEpochMs;

    public void observeHeartbeat(Instant receivedAt) {
        lastHeartbeatEpochMs = receivedAt.toEpochMilli();
        lastHeartbeat = StorageTime.encode(receivedAt);
    }

    @Transient
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public Long getLastHeartbeatAgeSeconds() {
        if (lastHeartbeatEpochMs != null) {
            return Duration.between(Instant.ofEpochMilli(lastHeartbeatEpochMs), Instant.now()).getSeconds();
        }
        return lastHeartbeat == null ? null : Duration.between(lastHeartbeat, StorageTime.now()).getSeconds();
    }

    @Column(name = "cpu_usage")
    private Double cpuUsage;

    @Column(name = "mem_usage")
    private Double memUsage;

    @Column(name = "disk_usage")
    private Double diskUsage;

    // The three nullable percentages and this envelope form one latest sample, independent of liveness.
    @JsonIgnore
    @Column(name = "metric_generation")
    private Long metricGeneration;

    @JsonIgnore
    @Column(name = "metric_sample_id", length = 64)
    private String metricSampleId;

    @JsonIgnore
    @Column(name = "metric_sampled_at")
    private LocalDateTime metricSampledAt;

    @JsonIgnore
    @Column(name = "metric_received_at")
    private LocalDateTime metricReceivedAt;

    @Column(name = "registered_at")
    private LocalDateTime registeredAt;

    @Column(name = "registered_epoch_ms")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private Long registeredEpochMs;

    /** Older registered Agents may have only a heartbeat or version recorded. */
    public static boolean hasRegistrationEvidence(boolean recordedRegistration, boolean recordedHeartbeat, String version) {
        return recordedRegistration || recordedHeartbeat || (version != null && !version.isBlank());
    }

    public void observeRegistration(Instant receivedAt) {
        if (registeredAt != null) return;
        registeredEpochMs = receivedAt.toEpochMilli();
        registeredAt = StorageTime.encode(receivedAt);
    }

    /** Last bounded diagnostic snapshot from the Agent; never contains credentials. */
    @JsonIgnore
    @Column(name = "runtime_json", columnDefinition = "MEDIUMTEXT")
    private String runtimeJson;

    @Column(name = "runtime_updated_at")
    private LocalDateTime runtimeUpdatedAt;

    @JsonIgnore
    @Column(name = "runtime_generation")
    private Long runtimeGeneration;

    /** Derived from agent_bound_key/host_identity, not from the Agent's self-report. */
    @Transient
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private String authMode;

    @Transient
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private Long generation;

    /** A waiting install/switch/migration session currently owns this host's lifecycle. */
    @Transient
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private Boolean lifecyclePending;

    @Transient
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private Boolean connected;

    /** A live transport observation takes precedence over a stale heartbeat on inventory reads. */
    public Integer getStatus() {
        return observedStatus(status, connected);
    }

    public static Integer observedStatus(Integer heartbeat, Boolean connected) {
        return Boolean.FALSE.equals(connected) ? Integer.valueOf(0) : heartbeat;
    }

    /** DELETING while a managed uninstall ticket is still being finalized. */
    @Column(name = "lifecycle_state", length = 32)
    private String lifecycleState;

    /** Parsed runtime_json for API responses; null for older Agents. */
    @Transient
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private com.easyshell.server.model.dto.AgentRuntimeReport runtime;
}
