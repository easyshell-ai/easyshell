package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
final class MonitorMetricReader extends MonitorReader.Retained {
    static final String DOMAIN = "MONITOR_METRIC";
    static final String PREFIX = "monitor_metric";
    static final String POINT = "m.probe_id,m.run_id,m.metric_key,m.value_double,m.unit,m.recorded_at";

    MonitorMetricReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, """
                monitor_metric_point m LEFT JOIN monitor_probe_run r ON r.id=m.run_id AND r.probe_id=m.probe_id
                """ + MonitorRunReader.VERSIONED_SOURCE, "m.id", "m.recorded_at",
                POINT + ",p.kind,r.probe_version,r.reading_valid,r.trusted,r.dispatch_generation");
    }

    @Override protected Map<String, String> filters() { return Map.of("probeId", "m.probe_id"); }

    @Override protected String hostCondition(boolean generation) {
        return host("r.dispatch_agent_id", "r.dispatch_generation", generation);
    }

    @Override protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        item.putAll(point(row, row.getLong("site_id")));
        item.put("title", item.get("metric") + " #" + row.getLong("site_id"));
        item.put("probeVersion", row.getObject("probe_version", Long.class));
        item.put("sourceKind", code(row.getString("kind"), KINDS));
        item.put("generation", row.getObject("dispatch_generation", Long.class));
        item.put("readingValid", row.getObject("reading_valid", Boolean.class));
        item.put("trusted", row.getObject("trusted", Boolean.class));
        if (detail) {
            var evidence = new Detail(item);
            if (row.getString("kind") == null) evidence.missing("sourceKind", "PROBE_REVISION_UNAVAILABLE");
            if (item.get("probeVersion") == null) evidence.missing("probeVersion", "RUN_VERSION_NOT_RECORDED");
            if (item.get("value") == null) evidence.missing("value", "NUMERIC_METRIC_UNAVAILABLE");
        }
    }

    static Map<String, Object> point(ResultSet row, long id) throws SQLException {
        var item = new LinkedHashMap<String, Object>();
        metric(item, row.getString("metric_key"), row.getString("unit"));
        var value = finite(row.getObject("value_double", Double.class));
        if ("UNKNOWN".equals(item.get("metric"))) value = null;
        item.put("ref", "monitor_metric:" + id);
        item.put("status", value == null ? "UNAVAILABLE" : "RECORDED");
        item.put("value", value);
        item.put("recordedAt", time(row, "recorded_at"));
        item.put("probeId", row.getLong("probe_id"));
        item.put("runRef", "monitor_run:" + row.getLong("run_id"));
        return item;
    }
}
