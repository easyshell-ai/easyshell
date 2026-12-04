package com.easyshell.server.ai.service;

import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** Separate from Shell policy; each enablement has a new consent identifier. */
@Service
public class McpAutoApprovalPreference {
    private final JdbcTemplate jdbc;
    private final LiteUserAccess users;
    private final AuditLogService audit;

    public McpAutoApprovalPreference(JdbcTemplate jdbc, LiteUserAccess users, AuditLogService audit) {
        this.jdbc = jdbc;
        this.users = users;
        this.audit = audit;
    }

    public boolean enabled(Long actor) {
        return consent(actor, false) != null;
    }

    public boolean matches(Long actor, String expected, boolean lock) {
        return expected != null && expected.equals(consent(actor, lock));
    }

    String consent(Long actor, boolean lock) {
        var values = jdbc.queryForList("SELECT config_value FROM system_config WHERE config_key=?"
                + (lock ? " FOR UPDATE" : ""), String.class, key(actor));
        if (values.isEmpty()) return null;
        String value = values.get(0);
        return value.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}") ? value : null;
    }

    @Transactional
    public boolean save(Long actor, boolean enabled, String sourceIp) {
        var user = users.requireActive(actor);
        // Serialize first-time inserts as well as preference changes for this account.
        jdbc.queryForList("SELECT id FROM sys_user WHERE id=? FOR UPDATE", Long.class, actor);
        String previous = consent(actor, true);
        if ((previous != null) == enabled) return enabled;
        String value = enabled ? UUID.randomUUID().toString() : "off";
        int updated = jdbc.update("UPDATE system_config SET config_value=?,updated_at=CURRENT_TIMESTAMP(6) WHERE config_key=?",
                value, key(actor));
        if (updated == 0) {
            jdbc.update("INSERT INTO system_config(config_key,config_value,config_group,created_at,updated_at) "
                    + "VALUES(?,?,'ai-mcp-consent',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))", key(actor), value);
        }
        audit.logSync(actor, user.getUsername(), "AI_MCP_AUTO_APPROVAL_POLICY", "user", actor.toString(),
                "enabled=" + enabled, sourceIp, "success");
        return enabled;
    }

    private static String key(Long actor) {
        return "ai.external-mcp-consent.user." + actor;
    }
}
