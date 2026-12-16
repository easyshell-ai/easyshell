package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/** A Lite session can have several operators. Neither its creator nor another session grants consent. */
@Service
public class McpAutoApprovalPreference {
    private static final Pattern CONSENT_ID = Pattern.compile("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}");
    private final JdbcTemplate jdbc;
    private final LiteUserAccess users;
    private final AuditLogService audit;

    public McpAutoApprovalPreference(JdbcTemplate jdbc, LiteUserAccess users, AuditLogService audit) {
        this.jdbc = jdbc;
        this.users = users;
        this.audit = audit;
    }

    public record Policy(boolean enabled, long version) { }

    private record Stored(String id, long version) {
        String token() {
            // Legacy account tokens were bare UUIDs. Only a versioned, scoped token can match.
            return id == null || !CONSENT_ID.matcher(id).matches() || version < 1 ? null : version + ":" + id;
        }
    }

    public Policy get(Long actor, String sessionId) {
        users.requireActive(actor);
        requireSession(actor, sessionId, false);
        var setting = stored(actor, sessionId, false);
        return new Policy(setting.token() != null, setting.version());
    }

    /** Use real business bindings as well as reserved IDs, including completed investigations. */
    public boolean ordinarySession(Long actor, String sessionId, boolean lock) {
        if (actor == null || actor <= 0 || sessionId == null || sessionId.isBlank() || sessionId.length() > 64) return false;
        String lower = sessionId.toLowerCase(Locale.ROOT);
        if (lower.startsWith("scan_") || lower.startsWith("ops_")) return false;
        return jdbc.queryForList("""
                SELECT s.id FROM ai_chat_session s
                JOIN sys_user u ON u.id=? AND u.status=1
                LEFT JOIN ai_ops_start o ON o.session_id=s.id
                LEFT JOIN ai_ops_incident i ON i.session_id=s.id
                LEFT JOIN host_security_scan h ON h.ai_session_id=s.id
                LEFT JOIN host_security_scan a ON a.active_session_id=s.id
                LEFT JOIN ai_chat_scan_action d ON d.investigation_session_id=s.id
                WHERE s.id=? AND s.archived_at IS NULL AND s.parent_session_id IS NULL
                  AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL
                  AND s.review_incident_ref IS NULL AND o.session_id IS NULL AND i.id IS NULL
                  AND h.id IS NULL AND a.id IS NULL AND d.action_id IS NULL
                """ + (lock ? " FOR UPDATE" : ""), String.class, actor, sessionId).equals(List.of(sessionId));
    }

    private void requireSession(Long actor, String sessionId, boolean lock) {
        if (!ordinarySession(actor, sessionId, lock)) throw new BusinessException(409, "MCP_ORDINARY_SESSION_REQUIRED");
    }

    private Stored stored(Long actor, String sessionId, boolean lock) {
        var values = jdbc.query("""
                SELECT consent_id,version FROM ai_mcp_session_consent WHERE session_id=? AND actor_id=?
                """ + (lock ? " FOR UPDATE" : ""), (rs, n) -> new Stored(rs.getString(1), rs.getLong(2)), sessionId, actor);
        return values.isEmpty() ? new Stored(null, 0) : values.get(0);
    }

    /** The staging transaction holds the session lock until the frozen question commits. */
    String consent(Long actor, String sessionId) {
        requireSession(actor, sessionId, true);
        return stored(actor, sessionId, true).token();
    }

    public boolean matches(Long actor, String sessionId, String expected) {
        return expected != null && ordinarySession(actor, sessionId, true)
                && expected.equals(stored(actor, sessionId, true).token());
    }

    @Transactional
    public Policy save(Long actor, String sessionId, boolean enabled, Long version, String sourceIp) {
        var user = users.requireActive(actor);
        if (version == null || version < 0) throw new BusinessException(400, "MCP_AUTO_APPROVAL_VERSION_REQUIRED");
        // The session lock serializes first writes too. Even OFF -> OFF fences an older enable request.
        requireSession(actor, sessionId, true);
        if (stored(actor, sessionId, true).version() != version) throw conflict();
        String id = enabled ? UUID.randomUUID().toString() : null;
        if (version == 0) {
            jdbc.update("INSERT INTO ai_mcp_session_consent(session_id,actor_id,version,consent_id) VALUES(?,?,1,?)",
                    sessionId, actor, id);
        } else if (jdbc.update("""
                UPDATE ai_mcp_session_consent SET consent_id=?,version=version+1,updated_at=CURRENT_TIMESTAMP(6)
                WHERE session_id=? AND actor_id=? AND version=?
                """, id, sessionId, actor, version) != 1) {
            throw conflict();
        }
        audit.logSync(actor, user.getUsername(), "AI_MCP_AUTO_APPROVAL_POLICY", "ai_chat_session", sessionId,
                "enabled=" + enabled + ";version=" + (version + 1), sourceIp, "success");
        return new Policy(enabled, version + 1);
    }

    private static BusinessException conflict() {
        return new BusinessException(409, "MCP_AUTO_APPROVAL_VERSION_CONFLICT");
    }
}
