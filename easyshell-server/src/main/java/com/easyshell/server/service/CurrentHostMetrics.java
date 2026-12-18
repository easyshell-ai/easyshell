package com.easyshell.server.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;

/** A longer heartbeat interval never extends the measurement window. */
final class CurrentHostMetrics {
    private CurrentHostMetrics() {}

    static boolean fresh(ResultSet row, LocalDateTime now) throws SQLException {
        String id = row.getString("metric_sample_id");
        if (id == null || id.isBlank() || row.getLong("metric_generation") != row.getLong("generation")) return false;
        var sampled = row.getObject("metric_sampled_at", LocalDateTime.class);
        var received = row.getObject("metric_received_at", LocalDateTime.class);
        var cutoff = now.minusSeconds(90);
        return sampled != null && received != null && sampled.isAfter(cutoff) && received.isAfter(cutoff)
                && !received.isAfter(now) && !sampled.isAfter(received.plusSeconds(5));
    }

    static Double percent(ResultSet row, String column) throws SQLException {
        Double value = row.getObject(column, Double.class);
        return value != null && value >= 0 && value <= 100 ? value : null;
    }
}
