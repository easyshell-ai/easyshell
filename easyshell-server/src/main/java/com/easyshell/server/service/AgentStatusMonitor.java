package com.easyshell.server.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentRepository.HeartbeatStatus;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;

@Slf4j
@Component
@RequiredArgsConstructor
public class AgentStatusMonitor {

    private static final int MIN_PERIOD_SECONDS = 30;
    private static final int ONLINE = 1;
    private static final int UNSTABLE = 2;
    private static final int OFFLINE = 0;

    private final AgentRepository agentRepository;
    private final MetricSnapshotRepository metricSnapshotRepository;
    private final TaskService taskService;
    private final AgentWebSocketHandler agentWebSocketHandler;
    private final HostIdentityService hostIdentityService;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper json;

    @Scheduled(fixedRate = 30000)
    public void checkAgentStatus() {
        Instant now = Instant.now();
        Instant threshold = now.minusSeconds(2 * MIN_PERIOD_SECONDS);
        var candidates = agentRepository.findStatusCandidates(threshold.toEpochMilli(), StorageTime.encode(threshold));
        for (var candidate : candidates) {
            if (nextStatus(candidate, now) != candidate.getStatus()) {
                transactionTemplate.executeWithoutResult(status -> updateCurrentStatus(candidate));
            }
        }
    }

    private void updateCurrentStatus(HeartbeatStatus candidate) {
        String id = candidate.getId();
        var identity = hostIdentityService.lockExisting(id);
        if (identity == null || !identity.active() || !id.equals(identity.agentId())
                || identity.generation() != candidate.getGeneration()) return;
        // A heartbeat, deletion or config change may have committed while waiting for the lock.
        var current = agentRepository.findHeartbeatStatus(id).orElse(null);
        if (current == null || !id.equals(current.getId()) || current.getGeneration() != identity.generation()) return;
        Instant now = Instant.now();
        int next = nextStatus(current, now);
        if (next != current.getStatus()
                && agentRepository.changeHeartbeatStatus(id, current.getStatus(), next, StorageTime.encode(now)) == 1) {
            log.info("Agent {} status changed from {} to {}", id, current.getStatus(), next);
        }
    }

    int nextStatus(HeartbeatStatus agent, Instant now) {
        int current = agent.getStatus();
        if (current != ONLINE && current != UNSTABLE) return current;
        Instant heartbeat = agent.getHeartbeatEpochMs() == null ? StorageTime.instant(agent.getHeartbeatTime())
                : Instant.ofEpochMilli(agent.getHeartbeatEpochMs());
        if (heartbeat != null) {
            int override = overrideInterval(agent.getOverrideJson());
            int desired = override > 0 ? override : AgentConfigService.interval(agent.getGlobalInterval());
            int previous = previousInterval(agent.getPreviousRuntime());
            int period = Math.max(MIN_PERIOD_SECONDS, Math.min(desired, previous));
            Instant baseline = heartbeat;
            if (previous > period) {
                // A shorter timer starts at the edit. Only bridge a previously healthy cycle;
                // the report can never choose the timeout or move the baseline past the server edit.
                Instant changed = StorageTime.instant(override > 0 ? agent.getOverrideChangedAt() : agent.getGlobalChangedAt());
                if (changed != null && changed.isAfter(heartbeat) && !changed.isAfter(now)
                        && changed.isBefore(heartbeat.plusSeconds(2L * previous))) baseline = changed;
            }
            long age = Duration.between(baseline, now).getSeconds();
            if (age < 2L * period) return current;
            if (age < 3L * period) return UNSTABLE;
        }
        // Only an authenticated registration or heartbeat can restore ONLINE.
        return agentWebSocketHandler.isAgentConnected(agent.getId(), agent.getGeneration()) ? UNSTABLE : OFFLINE;
    }

    private int previousInterval(String stored) {
        if (stored == null || stored.isBlank()) return 0;
        try {
            var report = json.readValue(stored, AgentRuntimeReport.class);
            return report != null && AgentConfigService.verifiedHash(report) != null ? report.getHeartbeatInterval() : 0;
        } catch (JsonProcessingException invalid) {
            return 0;
        }
    }

    private int overrideInterval(String stored) {
        if (stored == null || stored.isBlank()) return 0;
        try {
            return AgentConfigService.interval(json.readTree(stored).path("heartbeatInterval").asText());
        } catch (JsonProcessingException invalid) {
            return 0;
        }
    }

    /**
     * Check for jobs stuck in running/pending state beyond their task timeout.
     * Runs every 30 seconds.
     */
    @Scheduled(fixedRate = 30000)
    public void checkJobTimeouts() {
        try {
            taskService.timeoutStaleJobs();
        } catch (Exception e) {
            log.error("Error checking job timeouts", e);
        }
    }

    @Scheduled(cron = "0 0 3 * * ?", zone = "${EASYSHELL_MAINTENANCE_ZONE:UTC}")
    public void cleanupOldMetrics() {
        LocalDateTime threshold = LocalDateTime.now().minusDays(30);
        int total = 0;
        int deleted;
        do {
            deleted = metricSnapshotRepository.deleteBatchBefore(threshold, 5000);
            total += deleted;
        } while (deleted == 5000);
        if (total > 0) {
            log.info("Cleaned up {} old metric snapshots", total);
        }
    }
}
