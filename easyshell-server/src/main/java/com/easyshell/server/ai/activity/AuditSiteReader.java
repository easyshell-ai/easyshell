package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Only explicitly registered resource/action pairs are site activity. */
@Component
final class AuditSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "AUDIT";
    private static final String PREFIX = "audit";
    private static final Map<String, List<String>> ACTIVITIES = Map.ofEntries(
            Map.entry("AGENT", List.of("TERMINAL_OPEN", "TERMINAL_COMMAND", "TERMINAL_CLOSE")),
            Map.entry("FILE", List.of("FILE_LIST", "FILE_DOWNLOAD", "FILE_UPLOAD", "FILE_MKDIR",
                    "FILE_DELETE", "FILE_RENAME", "FILE_TRANSFER")),
            Map.entry("HOST_SECURITY_NOTIFICATION", List.of("SECURITY_NOTIFICATION_SUBMIT", "SECURITY_NOTIFICATION_RESULT")),
            Map.entry("AI_INSPECT_REPORT", List.of("SCHEDULED_REPORT_NOTIFY")),
            Map.entry("MONITOR_DELIVERY", List.of("MONITOR_ACK_UNKNOWN")),
            Map.entry("SYSTEM_CONFIG", List.of("UPDATE_CONFIG", "DELETE_CONFIG", "REFRESH_AI_CACHE")),
            Map.entry("AI_CONFIG", List.of("UPDATE_AI_CONFIG")),
            Map.entry("AI_RISK", List.of("UPDATE_RISK_RULES")),
            Map.entry("AI_AGENT_SLOT", List.of("UPDATE_AI_AGENT", "RESET_AI_AGENT", "SELECT_DEFAULT_AI_AGENT")),
            Map.entry("AI_AGENT", List.of("CREATE_AI_AGENT", "UPDATE_AI_AGENT", "TOGGLE_AI_AGENT", "DELETE_AI_AGENT")),
            Map.entry("AI_EXTENSION", List.of("AI_EXTENSION_INSTALL", "AI_EXTENSION_ENABLE", "AI_EXTENSION_DISABLE",
                    "AI_SKILL_UPDATE", "AI_SKILL_ROLLBACK", "AI_SKILL_UNINSTALL", "AI_MCP_DISCOVER")),
            Map.entry("SCRIPT", List.of("CREATE_SCRIPT", "UPDATE_SCRIPT", "DELETE_SCRIPT")),
            Map.entry("TAG", List.of("CREATE_TAG", "UPDATE_TAG", "DELETE_TAG", "ADD_AGENT_TAG", "REMOVE_AGENT_TAG")),
            Map.entry("CLUSTER", List.of("CREATE_CLUSTER", "UPDATE_CLUSTER", "DELETE_CLUSTER", "ADD_CLUSTER_AGENTS",
                    "UPDATE_CLUSTER_AGENT_FIELDS", "REMOVE_CLUSTER_AGENTS", "REMOVE_CLUSTER_AGENT")),
            Map.entry("AI_SCHEDULED_TASK", List.of("CREATE_SCHEDULED_TASK", "UPDATE_SCHEDULED_TASK",
                    "DELETE_SCHEDULED_TASK", "ENABLE_SCHEDULED_TASK", "DISABLE_SCHEDULED_TASK", "MANUAL_RUN_SCHEDULED_TASK")));
    private static final Set<String> ACTIONS = ACTIVITIES.values().stream()
            .flatMap(List::stream).collect(Collectors.toUnmodifiableSet());
    private static final String ALLOWED = ACTIVITIES.entrySet().stream()
            .map(entry -> "(UPPER(a.resource_type)='" + entry.getKey() + "' AND a.action IN ('"
                    + String.join("','", entry.getValue()) + "'))")
            .collect(Collectors.joining(" OR ", "(", ")"));
    // The delivery writers record the scan/report account, not a person who sent the notification.
    private static final String OPERATOR = """
            CASE WHEN a.action NOT IN ('SECURITY_NOTIFICATION_SUBMIT','SECURITY_NOTIFICATION_RESULT',
                                       'SCHEDULED_REPORT_NOTIFY') THEN a.user_id END
            """;
    private static final String STATUS = """
            CASE WHEN a.action='TERMINAL_COMMAND' AND UPPER(a.result)='SUCCESS' THEN 'RECORDED'
                 WHEN UPPER(a.result) IN ('FAILED','FAILURE') THEN 'FAILED'
                 WHEN UPPER(a.result) IN ('SUCCESS','SKIPPED','PARTIAL','PENDING','DELIVERED') THEN UPPER(a.result)
                 ELSE 'UNKNOWN' END
            """;
    private static final Set<String> STATES = Set.of("RECORDED", "SUCCESS", "FAILED", "SKIPPED",
            "PARTIAL", "PENDING", "DELIVERED", "UNKNOWN");

    AuditSiteReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "audit_log a", "a.id", "a.created_at",
                "a.action, " + OPERATOR + " AS operator_id, " + STATUS + " AS state_code");
    }

    @Override
    protected String condition() {
        return "a.id>0 AND a.created_at<=:asOf AND REGEXP_LIKE(a.action,'^[A-Z_]+$','c') AND " + ALLOWED;
    }

    @Override protected Map<String, String> filters() { return Map.of("operatorId", OPERATOR, "status", STATUS); }
    @Override protected Set<String> statuses() { return STATES; }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String action = code(row.getString("action"), ACTIONS);
        item.put("title", action + " #" + row.getLong("site_id"));
        item.put("action", action);
        item.put("status", code(row.getString("state_code"), STATES));
        long operator = row.getLong("operator_id");
        if (operator > 0) item.put("operatedBy", operator);
        if (detail && "TERMINAL_COMMAND".equals(action)) {
            item.put("coverage", "PARTIAL");
            item.put("missing", Map.of("executionResult", "NOT_RECORDED"));
        }
    }
}
