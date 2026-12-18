package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Agent configuration v2 and per-host overrides. Only heartbeatInterval and logLevel are
 * editable; everything else remains an Agent-reported diagnostic value.
 */
@Service
public class AgentConfigService {

    public static final String KEY_HEARTBEAT = "agent.heartbeat.interval";
    public static final String KEY_LOG_LEVEL = "agent.log.level";
    public static final List<String> EDITABLE = List.of("heartbeatInterval", "logLevel");
    private static final Set<String> ALLOWED = Set.of("heartbeatInterval", "logLevel");
    private static final Set<String> LOG_LEVELS = Set.of("debug", "info", "warn", "error");

    private final JdbcTemplate jdbc;
    private final SystemConfigService systemConfigs;
    private final AgentServerUrlService serverUrls;
    private final AuditLogService audit;
    private final ObjectMapper json;

    public AgentConfigService(JdbcTemplate jdbc, SystemConfigService systemConfigs,
            AgentServerUrlService serverUrls, AuditLogService audit, ObjectMapper json) {
        this.jdbc = jdbc;
        this.systemConfigs = systemConfigs;
        this.serverUrls = serverUrls;
        this.audit = audit;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public ConfigV2 configV2(String agentId) {
        // The controller holds the authenticated identity lock. Read all effective inputs in one snapshot.
        var inputs = jdbc.queryForObject("""
                SELECT (SELECT config_value FROM system_config WHERE config_key='agent.heartbeat.interval'),
                       (SELECT config_value FROM system_config WHERE config_key='server.external-url'),
                       (SELECT config_json FROM agent_config_override WHERE agent_id=?
                            AND OCTET_LENGTH(agent_id)=OCTET_LENGTH(?) AND CAST(agent_id AS BINARY(256))=CAST(? AS BINARY(256))),
                       EXISTS(SELECT 1 FROM agent_bound_key WHERE agent_id=?
                            AND OCTET_LENGTH(agent_id)=OCTET_LENGTH(?) AND CAST(agent_id AS BINARY(256))=CAST(? AS BINARY(256)))
                """, (rs, row) -> new Inputs(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)),
                agentId, agentId, agentId, agentId, agentId, agentId);
        var values = effective(inputs.heartbeat(), parseOverride(inputs.override()));
        String serverUrl;
        try {
            serverUrl = serverUrls.resolve(inputs.url()).orElse("");
        } catch (BusinessException invalid) {
            // A broken advertised URL must not stop Agents from applying live config.
            serverUrl = "";
        }
        return new ConfigV2(hash(values), values, serverUrl, inputs.bound() ? "bound" : "legacy");
    }

    private record Inputs(String heartbeat, String url, String override, boolean bound) {}

    @Transactional(readOnly = true)
    public HostConfig hostConfig(String agentId) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw new BusinessException(404, "Agent not found");
        }
        var rows = jdbc.query("""
                SELECT a.id,i.agent_id,o.agent_id,o.config_json,
                       (SELECT config_value FROM system_config WHERE config_key='agent.heartbeat.interval'),
                       CASE WHEN a.runtime_generation=i.generation THEN a.runtime_json END
                FROM agent a JOIN host_identity i ON i.agent_id=a.id AND i.active=1 AND i.generation>0
                LEFT JOIN agent_config_override o ON o.agent_id=a.id WHERE a.id=?
                """, (rs, index) -> {
            if (!agentId.equals(rs.getString(1)) || !agentId.equals(rs.getString(2))) {
                throw new BusinessException(404, "Agent not found");
            }
            String override = agentId.equals(rs.getString(3)) ? rs.getString(4) : null;
            return hostConfig(effective(rs.getString(5), parseOverride(override)), runtimeReport(rs.getString(6)));
        }, agentId);
        if (rows.size() != 1) throw new BusinessException(404, "Agent not found");
        return rows.get(0);
    }

    private static HostConfig hostConfig(Map<String, String> desired, AgentRuntimeReport reported) {
        Map<String, Object> desiredView = view(desired);
        Map<String, Object> appliedView = new LinkedHashMap<>();
        String appliedHash = null;
        if (reported != null) {
            if (reported.getHeartbeatInterval() != null) {
                appliedView.put("heartbeatInterval", reported.getHeartbeatInterval());
            }
            if (reported.getLogLevel() != null) appliedView.put("logLevel", reported.getLogLevel());
            appliedHash = verifiedHash(reported);
        }
        String desiredHash = hash(desired);
        boolean pending = appliedHash != null && !appliedHash.equals(desiredHash);
        return new HostConfig(desiredView, appliedView, desiredHash, appliedHash, pending, EDITABLE);
    }

    @Transactional
    public HostConfig updateHostConfig(ReviewedHost host, Map<String, Object> body, long actorId, String actorName) {
        host.lock(jdbc);
        String agentId = host.agentId();
        Map<String, Object> overrides = lockOverride(agentId);
        overrides.putAll(normalizeEdits(body));
        if (overrides.isEmpty()) {
            jdbc.update("DELETE FROM agent_config_override WHERE agent_id=?", agentId);
        } else {
            String serialized;
            try {
                serialized = json.writeValueAsString(overrides);
            } catch (Exception invalid) {
                throw BusinessException.coded(400, "CONFIG_SERIALIZATION_FAILED");
            }
            jdbc.update("INSERT INTO agent_config_override(agent_id, config_json, updated_by, updated_at) "
                            + "VALUES(?,?,?,CURRENT_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE "
                            + "config_json=?, updated_by=?, updated_at=CURRENT_TIMESTAMP(6)",
                    agentId, serialized, actorId, serialized, actorId);
        }
        audit.logSync(actorId, actorName == null || actorName.isBlank() ? "system" : actorName,
                "AGENT_CONFIG_UPDATE", "agent", agentId,
                "keys=" + String.join(",", new java.util.TreeSet<>(body.keySet())), null, "success");
        return hostConfig(agentId);
    }

    public static Map<String, Object> normalizeEdits(Map<String, Object> body) {
        if (body == null) throw BusinessException.coded(400, "CONFIG_BODY_REQUIRED");
        Map<String, Object> edits = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            if (!ALLOWED.contains(entry.getKey())) {
                throw BusinessException.coded(400, "CONFIG_KEY_NOT_EDITABLE");
            }
            if ("heartbeatInterval".equals(entry.getKey())) {
                int value = integerValue(entry.getValue());
                if (value < 1 || value > 3600) throw BusinessException.coded(400, "HEARTBEAT_INTERVAL_OUT_OF_RANGE");
                edits.put("heartbeatInterval", value);
            } else {
                String level = stringValue(entry.getValue());
                if (!LOG_LEVELS.contains(level)) throw BusinessException.coded(400, "LOG_LEVEL_INVALID");
                edits.put("logLevel", level);
            }
        }
        return edits;
    }

    String globalHeartbeat() {
        return systemConfigs.getAgentConfig().get(KEY_HEARTBEAT);
    }

    static Map<String, String> effective(String globalHeartbeat, Map<String, Object> override) {
        Map<String, String> values = new LinkedHashMap<>();
        int interval = interval(globalHeartbeat);
        values.put(KEY_HEARTBEAT, interval > 0 ? Integer.toString(interval) : "30");
        values.put(KEY_LOG_LEVEL, "info");
        if (override.get("heartbeatInterval") != null) {
            int value = integerValue(override.get("heartbeatInterval"));
            if (value >= 1 && value <= 3600) values.put(KEY_HEARTBEAT, String.valueOf(value));
        }
        if (override.get("logLevel") != null) {
            String level = stringValue(override.get("logLevel"));
            if (LOG_LEVELS.contains(level)) values.put(KEY_LOG_LEVEL, level);
        }
        return values;
    }

    /** Order-independent SHA-256 over length-prefixed canonical key/value pairs. */
    public static String hash(Map<String, String> values) {
        StringBuilder canonical = new StringBuilder();
        new TreeMap<>(values).forEach((key, value) -> canonical.append(key).append('=')
                .append(value == null ? 0 : value.length()).append(':')
                .append(value == null ? "" : value).append('\n'));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 unavailable", missing);
        }
    }

    static String verifiedHash(AgentRuntimeReport report) {
        Integer interval = report.getHeartbeatInterval();
        String level = report.getLogLevel();
        if (interval == null || interval < 1 || interval > 3600 || level == null || !LOG_LEVELS.contains(level)
                || report.getConfigHash() == null) return null;
        String digest = hash(Map.of(KEY_HEARTBEAT, interval.toString(), KEY_LOG_LEVEL, level));
        return digest.equals(report.getConfigHash()) ? digest : null;
    }

    static Map<String, Object> view(Map<String, String> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("heartbeatInterval", Integer.parseInt(values.getOrDefault(KEY_HEARTBEAT, "30")));
        result.put("logLevel", values.getOrDefault(KEY_LOG_LEVEL, "info"));
        return result;
    }

    private AgentRuntimeReport runtimeReport(String snapshot) {
        if (snapshot == null || snapshot.isBlank()) return null;
        try {
            return json.readValue(snapshot, AgentRuntimeReport.class);
        } catch (Exception invalid) {
            return null;
        }
    }

    private Map<String, Object> lockOverride(String agentId) {
        var rows = jdbc.query("SELECT agent_id,config_json FROM agent_config_override WHERE agent_id=? FOR UPDATE",
                (rs, row) -> {
                    if (agentId.equals(rs.getString(1))) return rs.getString(2);
                    throw BusinessException.coded(409, "AGENT_IDENTITY_CHANGED");
                }, agentId);
        return parseOverride(rows.isEmpty() ? null : rows.get(0));
    }

    Map<String, Object> parseOverride(String stored) {
        if (stored == null || stored.isBlank()) return new LinkedHashMap<>();
        try {
            return new LinkedHashMap<>(json.readValue(stored, new TypeReference<Map<String, Object>>() { }));
        } catch (Exception invalid) {
            return new LinkedHashMap<>();
        }
    }

    static int interval(String value) {
        if (value == null) return 0;
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed >= 1 && parsed <= 3600 ? parsed : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    private static int integerValue(Object value) {
        if (value instanceof Integer || value instanceof Long) {
            Number number = (Number) value;
            long parsed = number.longValue();
            if (parsed < Integer.MIN_VALUE || parsed > Integer.MAX_VALUE) throw BusinessException.coded(400, "INVALID_CONFIG_VALUE");
            return (int) parsed;
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException invalid) {
                throw BusinessException.coded(400, "INVALID_CONFIG_VALUE");
            }
        }
        throw BusinessException.coded(400, "INVALID_CONFIG_VALUE");
    }

    private static String stringValue(Object value) {
        if (value instanceof String text && !text.isBlank()) return text.trim().toLowerCase(java.util.Locale.ROOT);
        throw BusinessException.coded(400, "INVALID_CONFIG_VALUE");
    }

    public record ConfigV2(String hash, Map<String, String> values, String serverUrl, String mode) { }

    public record HostConfig(Map<String, Object> desired, Map<String, Object> applied,
                             String desiredHash, String appliedHash, boolean pending,
                             List<String> editable) { }

    public static List<String> editableKeys() {
        return new ArrayList<>(EDITABLE);
    }
}
