package com.easyshell.server.service.impl;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.service.HostIdentityService.Identity;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** The caller holds the current identity lock. Persist the snapshot with the existing Agent update. */
final class AgentHeartbeatSample {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private AgentHeartbeatSample() {}

    static boolean capture(Agent agent, Identity identity, AgentHeartbeatRequest request, LocalDateTime receivedAt) {
        if (identity == null || !identity.active() || identity.generation() <= 0
                || !identity.agentId().equals(agent.getId()) || !identity.agentId().equals(request.getAgentId())) {
            return false;
        }
        boolean legacy = request.getSampleId() == null && request.getSampledAt() == null
                && request.getCpuValid() == null && request.getMemValid() == null && request.getDiskValid() == null;
        String id = legacy ? "legacy:" + UUID.randomUUID() : request.getSampleId();
        LocalDateTime sampledAt = legacy ? receivedAt : parse(request.getSampledAt());
        if (id == null || !ID.matcher(id).matches() || sampledAt == null || sampledAt.isAfter(receivedAt.plusSeconds(5))
                || !sampledAt.isAfter(receivedAt.minusSeconds(90))) return false;
        if (Objects.equals(agent.getMetricGeneration(), identity.generation())
                && (id.equals(agent.getMetricSampleId()) || agent.getMetricSampledAt() != null
                && !sampledAt.isAfter(agent.getMetricSampledAt()))) return false;

        agent.setMetricGeneration(identity.generation());
        agent.setMetricSampleId(id);
        agent.setMetricSampledAt(sampledAt);
        agent.setMetricReceivedAt(receivedAt);
        agent.setCpuUsage(percent(request.getCpuUsage(), request.getCpuValid(), legacy));
        agent.setMemUsage(percent(request.getMemUsage(), request.getMemValid(), legacy));
        agent.setDiskUsage(percent(request.getDiskUsage(), request.getDiskValid(), legacy));
        return true;
    }

    private static LocalDateTime parse(String value) {
        if (value == null || value.length() > 40) return null;
        try {
            return StorageTime.encode(Instant.parse(value)).truncatedTo(ChronoUnit.MICROS);
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private static Double percent(Double value, Boolean valid, boolean legacy) {
        if (value == null || !Double.isFinite(value) || value < 0 || value > 100) return null;
        // Legacy collectors report zero on error as well as on a successful idle measurement.
        return (legacy ? value > 0 : Boolean.TRUE.equals(valid)) ? value : null;
    }
}
