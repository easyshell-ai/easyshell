package com.easyshell.server.service;

import com.easyshell.server.model.entity.Agent;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;

/** A longer heartbeat interval never extends the measurement window. */
public final class CurrentHostMetrics {
    private CurrentHostMetrics() {}

    static boolean fresh(ResultSet row, LocalDateTime now) throws SQLException {
        return row.getLong("metric_generation") == row.getLong("generation")
                && fresh(row.getString("metric_sample_id"), row.getObject("metric_sampled_at", LocalDateTime.class),
                row.getObject("metric_received_at", LocalDateTime.class), now);
    }

    public static boolean fresh(Agent agent, LocalDateTime now) {
        return agent.getGeneration() != null && fresh(agent, agent.getGeneration(), now);
    }

    /** JPA loads do not populate the transient generation. Use the caller's exact identity proof. */
    public static boolean fresh(Agent agent, long expectedGeneration, LocalDateTime now) {
        return expectedGeneration > 0 && agent.getMetricGeneration() != null
                && agent.getMetricGeneration() == expectedGeneration
                && fresh(agent.getMetricSampleId(), agent.getMetricSampledAt(), agent.getMetricReceivedAt(), now);
    }

    public record Usage(Double cpu, Double memory, Double disk) {
        private static final Usage UNKNOWN = new Usage(null, null, null);
    }

    public static Usage current(Agent agent, long expectedGeneration, LocalDateTime now) {
        if (!fresh(agent, expectedGeneration, now)) return Usage.UNKNOWN;
        return new Usage(percent(agent.getCpuUsage()), percent(agent.getMemUsage()), percent(agent.getDiskUsage()));
    }

    private static boolean fresh(String id, LocalDateTime sampled, LocalDateTime received, LocalDateTime now) {
        if (id == null || id.isBlank()) return false;
        var cutoff = now.minusSeconds(90);
        return sampled != null && received != null && sampled.isAfter(cutoff) && received.isAfter(cutoff)
                && !received.isAfter(now) && !sampled.isAfter(received.plusSeconds(5));
    }

    static Double percent(ResultSet row, String column) throws SQLException {
        return percent(row.getObject(column, Double.class));
    }

    public static Double percent(Double value) {
        return value != null && value >= 0 && value <= 100 ? value : null;
    }
}
