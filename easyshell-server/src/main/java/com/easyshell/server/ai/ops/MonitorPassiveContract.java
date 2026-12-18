package com.easyshell.server.ai.ops;

import com.easyshell.server.monitor.service.MonitorPassiveMembership;
import com.fasterxml.jackson.databind.JsonNode;

import java.sql.ResultSet;
import java.sql.SQLException;

/** The same single-field contract gates activation, evaluation, delivery and display. */
record MonitorPassiveContract(String metric, String aggregation, String target, Long generation, Long clusterId) {
    static boolean passive(String kind) {
        return "HEARTBEAT".equals(kind) || "CLUSTER".equals(kind);
    }

    static MonitorPassiveContract read(AiOpsStore store, ResultSet rs) throws SQLException {
        String kind = rs.getString("kind");
        if (!passive(kind) || !rs.getBoolean("script_free") || rs.getString("alert_json") != null
                || rs.getInt("interval_seconds") < 10 || rs.getInt("interval_seconds") > 86400) return null;
        try {
            return parse(kind, rs.getString("target"), rs.getString("target_agent_id"),
                    rs.getObject("target_generation", Long.class),
                    store.read(rs.getString("config_json"), JsonNode.class),
                    store.read(rs.getString("result_contract_json"), JsonNode.class));
        } catch (IllegalStateException malformed) {
            // A malformed contract must still allow stopping or retiring the source.
            return null;
        }
    }

    private static MonitorPassiveContract parse(String kind, String target, String agent, Long generation,
                                                 JsonNode config, JsonNode contract) {
        if (target == null || target.isBlank() || config == null || config.size() != 1
                || contract == null || contract.size() != 1) return null;
        JsonNode fields = contract.path("metrics");
        if (!fields.isArray() || fields.size() != 1 || fields.get(0).size() != 2
                || !"%".equals(fields.get(0).path("unit").textValue())) return null;
        String key = fields.get(0).path("key").textValue();
        if (!"cpu_percent".equals(key) && !"memory_percent".equals(key)) return null;
        String aggregation = config.path("aggregation").textValue();
        if ("HEARTBEAT".equals(kind)) {
            if (!"HOST".equals(aggregation) || !target.equals(agent) || generation == null || generation <= 0) return null;
            return new MonitorPassiveContract(key, aggregation, target, generation, null);
        }
        if (agent != null || generation != null || !("ANY".equals(aggregation) || "AVERAGE".equals(aggregation))) {
            return null;
        }
        try {
            long cluster = Long.parseLong(target);
            if (cluster > 0 && target.equals(Long.toString(cluster))) {
                return new MonitorPassiveContract(key, aggregation, target, null, cluster);
            }
        } catch (NumberFormatException invalid) {
            // Only canonical positive decimal cluster IDs have a scope.
        }
        return null;
    }

    MonitorPassiveMembership membership(AiOpsStore store) {
        return clusterId != null ? MonitorPassiveMembership.cluster(store.jdbc, clusterId)
                : MonitorPassiveMembership.host(store.jdbc, target, generation);
    }
}
