package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorProbeService.TrendView;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class MonitorProbeHistoryTest {
    private static final LocalDateTime HOUR = LocalDateTime.of(2026, 12, 15, 9, 0);
    private final DriverManagerDataSource data = new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(data);
    private final MonitorProbeHistory history = new MonitorProbeHistory(jdbc);

    @Test
    void maximumWidthUsesConstantStatementBudgetAndOnlyMeasuredRunsAdvanceTrends() throws SQLException {
        var fields = new LinkedHashMap<String, Metric>();
        for (int i = 0; i < MonitorProbeHistory.MAX_METRICS_PER_RUN; i++) {
            fields.put("field" + i, new Metric("field" + i, (double) i, null));
        }
        try (Connection real = data.getConnection()) {
            // Count application statements, not H2's internal emulation of MySQL upserts.
            var counted = mock(Connection.class, delegatesTo(real));
            var writer = new MonitorProbeHistory(new JdbcTemplate(new SingleConnectionDataSource(counted, true)));
            writer.recordMetrics(1, 2, 10, HOUR, fields, true);
            verify(counted, atMost(4)).prepareStatement(anyString());
            clearInvocations(counted);
            writer.recordMetrics(1, 2, 11, HOUR.plusMinutes(1), fields, true);
            verify(counted, atMost(3)).prepareStatement(anyString());
            clearInvocations(counted);
            writer.recordMetrics(1, 2, 12, HOUR.plusMinutes(2), fields, false);
            verify(counted).prepareStatement(anyString());
        }
        assertThat(jdbc.queryForList("""
                SELECT COUNT(*) FROM monitor_metric_point WHERE probe_id=1 GROUP BY run_id
                """, Integer.class)).containsExactly(fields.size(), fields.size(), fields.size());
        assertThat(history.trends(1, null, HOUR, HOUR.plusHours(1))).hasSize(fields.size())
                .allSatisfy(row -> {
                    assertThat(row.sampleCount()).isEqualTo(2);
                    assertThat(row.mean()).isEqualTo(fields.get(row.metricKey()).value());
                    assertThat(row.lastAt()).isEqualTo(HOUR.plusMinutes(1));
                });
    }

    @Test
    void mixedNewAndExistingBucketsRespectTimeOrderUnitVersionAndFiniteExtremes() {
        var latest = HOUR.plusMinutes(50).plusNanos(123_000);
        double max = Double.MAX_VALUE;
        history.recordTrend(1, -1, latest, new Metric("a", 7., "legacy"));
        history.recordMetrics(1, 2, 10, latest, Map.of(
                "a", new Metric("a", max, "s"), "b", new Metric("b", -max, null)), true);
        history.recordMetrics(1, 2, 11, HOUR, Map.of(
                "a", new Metric("a", -max, "ms"), "b", new Metric("b", -max, null),
                "c", new Metric("c", 3., "%")), true);
        assertThat(history.trends(1, null, HOUR, latest)).containsExactly(
                new TrendView(-1, "a", HOUR, "legacy", 1, 7, 7, 7, 7, latest),
                new TrendView(2, "a", HOUR, "s", 2, -max, max, 0, max, latest),
                new TrendView(2, "b", HOUR, null, 2, -max, -max, -max, -max, latest),
                new TrendView(2, "c", HOUR, "%", 1, 3, 3, 3, 3, HOUR));

        var next = Map.of("c", new Metric("c", 9., "%"), "d", new Metric("d", 6., ""));
        history.recordMetrics(1, 2, 12, HOUR, next, true);
        history.recordMetrics(1, 3, 13, HOUR, next, true);
        history.recordMetrics(1, 2, 14, HOUR.plusHours(1), next, true);
        assertThat(history.trends(1, "c", HOUR, HOUR.plusHours(1))).containsExactly(
                new TrendView(2, "c", HOUR, "%", 2, 3, 9, 6, 9, HOUR),
                new TrendView(3, "c", HOUR, "%", 1, 9, 9, 9, 9, HOUR),
                new TrendView(2, "c", HOUR.plusHours(1), "%", 1, 9, 9, 9, 9, HOUR.plusHours(1)));
    }

    @Test
    void databaseEquivalentKeysKeepSeparatePointsAndFoldInInputOrder() {
        for (String table : new String[]{"monitor_metric_point", "monitor_probe_trend"}) {
            jdbc.execute("ALTER TABLE " + table + " ALTER COLUMN metric_key VARCHAR_IGNORECASE(64) NOT NULL");
        }
        var fields = new LinkedHashMap<String, Metric>();
        fields.put("Load", new Metric("Load", 2., "first"));
        fields.put("load", new Metric("load", 8., "second"));
        history.recordMetrics(1, 2, 10, HOUR, fields, true);
        assertThat(jdbc.queryForList("SELECT metric_key FROM monitor_metric_point ORDER BY id", String.class))
                .containsExactly("Load", "load");
        assertThat(history.trends(1, null, HOUR, HOUR)).containsExactly(
                new TrendView(2, "Load", HOUR, "first", 2, 2, 8, 5, 8, HOUR));
    }
}
