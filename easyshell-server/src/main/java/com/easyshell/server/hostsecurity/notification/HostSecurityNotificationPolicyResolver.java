package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Resolves the only notification policy source:
 * <ul>
 *   <li>scheduled scan: {@code ai_scheduled_task.security_policy_json.notifyPolicy};</li>
 *   <li>manual scan: {@code SystemConfig security.notification.default-policy}, otherwise
 *       in-app only, never an external channel.</li>
 * </ul>
 * There is no second plan table and no model-supplied policy.
 */
@Slf4j
@Component
public class HostSecurityNotificationPolicyResolver {
    public static final String DEFAULT_POLICY_KEY = "security.notification.default-policy";

    private final HostSecurityScanRepository scans;
    private final HostSecurityObservationRepository observations;
    private final SystemConfigRepository configs;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public HostSecurityNotificationPolicyResolver(HostSecurityScanRepository scans,
                                                  HostSecurityObservationRepository observations,
                                                  SystemConfigRepository configs,
                                                  JdbcTemplate jdbc,
                                                  ObjectMapper json) {
        this.scans = scans;
        this.observations = observations;
        this.configs = configs;
        this.jdbc = jdbc;
        this.json = json;
    }

    public HostSecurityNotificationPolicy resolve(HostSecurityNotificationEvent event) {
        HostSecurityScan scan = scanFor(event);
        if (scan != null && scan.getScanType() == HostSecurityScanType.SCHEDULED) {
            return scheduledPolicy(scan);
        }
        return manualPolicy();
    }

    HostSecurityScan scanFor(HostSecurityNotificationEvent event) {
        if (event == null) return null;
        if (event.scanId() != null) {
            HostSecurityScan scan = scans.findById(event.scanId()).orElse(null);
            if (scan != null) return scan;
        }
        if (event.findingId() == null) return null;
        Long scanId = observations.findTopByFindingIdAndScanIdIsNotNullOrderByIdDesc(event.findingId())
                .map(HostSecurityObservation::getScanId)
                .orElse(null);
        return scanId == null ? null : scans.findById(scanId).orElse(null);
    }

    private HostSecurityNotificationPolicy scheduledPolicy(HostSecurityScan scan) {
        if (scan.getScheduledTaskId() == null) return HostSecurityNotificationPolicy.none();
        String raw = jdbc.query("SELECT security_policy_json FROM ai_scheduled_task WHERE id=?",
                (rs, n) -> rs.getString(1), scan.getScheduledTaskId())
                .stream().findFirst().orElse(null);
        if (raw == null || raw.isBlank()) return HostSecurityNotificationPolicy.none();
        try {
            JsonNode root = json.readTree(raw);
            if (root == null || !root.isObject()) return HostSecurityNotificationPolicy.none();
            // Use one complete policy; legacy routes must not override an edit or an event opt-out.
            JsonNode notifications = root.get("notifyPolicy");
            if (notifications == null) notifications = root.get("notifications");
            if (notifications == null) notifications = root.get("severityNotifyPolicy");
            return HostSecurityNotificationPolicy.parse(notifications);
        } catch (RuntimeException | java.io.IOException invalid) {
            log.warn("Security notification policy invalid task={} class={}",
                    scan.getScheduledTaskId(), invalid.getClass().getSimpleName());
            return HostSecurityNotificationPolicy.none();
        }
    }

    private HostSecurityNotificationPolicy manualPolicy() {
        String configured = configs.findByConfigKey(DEFAULT_POLICY_KEY)
                .map(SystemConfig::getConfigValue)
                .orElse(null);
        if (configured == null || configured.isBlank()) {
            return HostSecurityNotificationPolicy.inAppOnly();
        }
        try {
            return HostSecurityNotificationPolicy.parse(json.readTree(configured));
        } catch (RuntimeException | java.io.IOException invalid) {
            log.warn("Default security notification policy invalid; using in-app only");
            return HostSecurityNotificationPolicy.inAppOnly();
        }
    }
}
