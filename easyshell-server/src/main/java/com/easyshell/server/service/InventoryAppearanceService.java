package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.InventoryAppearance;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class InventoryAppearanceService {
    private static final String CREDENTIALS = "SELECT c.appearance_icon, c.appearance_color FROM host_credential c ";
    private static final String CLUSTERS = "SELECT appearance_icon, appearance_color FROM cluster WHERE id=?";
    private static final String LIVE_AGENTS = """
            FROM agent a JOIN host_identity h ON h.agent_id=a.id AND h.active=1 AND h.generation>0
            """;
    private static final String CURRENT_INSTALLS = """
            FROM host_managed_install i
            JOIN host_credential c ON c.id=i.credential_id AND c.target_revision=i.target_revision
            JOIN host_provision_attempt a ON a.id=i.attempt_id AND a.credential_id=c.id
                 AND a.target_revision=i.target_revision AND a.bootstrap_session_id=c.bootstrap_session_id
            JOIN agent_bootstrap_session s ON s.id=a.bootstrap_session_id AND s.agent_id=i.agent_id
            WHERE c.archived_at IS NULL AND i.lifecycle IN ('PREPARED','INSTALLED')
              AND a.operation IN ('INSTALL','TAKEOVER') AND s.operation='INSTALL'
              AND s.mode IN ('legacy','bound')
            """;
    private static final String SESSION_GENERATION = "COALESCE(s.generation,CASE WHEN s.mode='legacy' THEN 1 END)";

    private final JdbcTemplate jdbc;
    private final LiteUserAccess users;
    private final HostAclService hostAcl;
    private final AgentRepository agents;

    public record HostAppearances(Map<String, InventoryAppearance> agents, Map<String, InventoryAppearance> credentials) {}
    public record AppearanceView(InventoryAppearance appearance, Long generation) {}

    @Transactional(readOnly = true)
    public HostAppearances hosts(long actor) {
        var visible = hostAcl.requireActiveAgentIds(actor);
        var registered = jdbc.query("SELECT a.id,a.appearance_icon,a.appearance_color " + LIVE_AGENTS
                        + "WHERE (a.appearance_icon IS NOT NULL OR a.appearance_color IS NOT NULL)",
                rows -> {
                    var result = new HashMap<String, InventoryAppearance>();
                    while (rows.next()) {
                        String id = rows.getString("id");
                        if (visible.contains(id)) result.put(id, appearance(rows));
                    }
                    return result;
                });
        var pending = jdbc.query("""
                SELECT id,appearance_icon,appearance_color FROM host_credential
                WHERE archived_at IS NULL AND (appearance_icon IS NOT NULL OR appearance_color IS NOT NULL)
                """, rows -> {
                    var result = new HashMap<String, InventoryAppearance>();
                    while (rows.next()) result.put(rows.getString("id"), appearance(rows));
                    return result;
                });
        return new HostAppearances(registered, pending);
    }

    @Transactional(readOnly = true)
    public AppearanceView agent(long actor, String id) {
        requireHost(actor, id);
        return jdbc.query("SELECT h.generation,a.appearance_icon,a.appearance_color " + LIVE_AGENTS + "WHERE a.id=?",
                (rs, row) -> new AppearanceView(appearance(rs), rs.getLong("generation")), id)
                .stream().findFirst().orElseThrow(InventoryAppearanceService::missing);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InventoryAppearance updateAgent(long actor, String id, long generation, InventoryAppearance input) {
        var value = input.validated();
        var locked = jdbc.queryForList("SELECT generation FROM host_identity WHERE agent_id=? AND active=1 FOR UPDATE",
                Long.class, id);
        requireHost(actor, id);
        if (!locked.equals(List.of(generation))) {
            throw new BusinessException(409, "INVENTORY_HOST_CHANGED", "Host identity changed; reopen the editor");
        }
        jdbc.update("UPDATE agent SET appearance_icon=?,appearance_color=?,appearance_initialized=TRUE WHERE id=?",
                value.icon(), value.color(), id);
        return value;
    }

    @Transactional(readOnly = true)
    public AppearanceView credential(long actor, long id) {
        users.requireActive(actor);
        return new AppearanceView(read(CREDENTIALS + "WHERE c.id=? AND c.archived_at IS NULL", id), null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InventoryAppearance updateCredential(long actor, long id, InventoryAppearance input) {
        users.requireActive(actor);
        var value = input.validated();
        read(CREDENTIALS + "WHERE c.id=? AND c.archived_at IS NULL FOR UPDATE", id);
        // A stale pending editor cannot claim the registered identity or overwrite its glyph.
        if (!jdbc.queryForList("SELECT i.id " + CURRENT_INSTALLS
                        + " AND c.id=? AND i.registration_verified_at IS NOT NULL AND EXISTS "
                        + "(SELECT 1 FROM host_identity h WHERE h.agent_id=i.agent_id AND h.active=1"
                        + " AND h.generation=" + SESSION_GENERATION + ") LIMIT 1", String.class, id).isEmpty()) {
            throw new BusinessException(409, "INVENTORY_HOST_CHANGED", "Host registered; edit the registered host instead");
        }
        writeCredential(id, value);
        return value;
    }

    @Transactional(readOnly = true)
    public AppearanceView cluster(long actor, long id) {
        users.requireActive(actor);
        return new AppearanceView(read(CLUSTERS, id), null);
    }

    @Transactional
    public InventoryAppearance updateCluster(long actor, long id, InventoryAppearance input) {
        users.requireActive(actor);
        var value = input.validated();
        read(CLUSTERS + " FOR UPDATE", id);
        jdbc.update("UPDATE cluster SET appearance_icon=?,appearance_color=? WHERE id=?", value.icon(), value.color(), id);
        return value;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveNewCredential(long id, InventoryAppearance input) {
        if (input != null && !input.validated().usesDefaults()) writeCredential(id, input);
    }

    /**
     * Called under the authenticated Agent's identity lock just after recording its install proof.
     * Both directions must be unambiguous, and the exact install must match the frozen
     * credential revision, bootstrap session and generation. An address is never evidence.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void inheritRegisteredHost(String agentId, long generation, String verifiedInstall) {
        if (jdbc.queryForList("SELECT appearance_initialized FROM agent WHERE id=?", Boolean.class, agentId).contains(true)) {
            return;
        }
        var links = jdbc.query("SELECT i.id,i.credential_id,i.agent_id,i.registration_verified_at,"
                        + SESSION_GENERATION + " AS session_generation " + CURRENT_INSTALLS
                        + " AND ((i.agent_id=? AND " + SESSION_GENERATION + "=?) OR i.credential_id="
                        + "(SELECT credential_id FROM host_managed_install WHERE id=?)) LIMIT 2",
                (rs, row) -> new InstallLink(rs.getString("id"), rs.getLong("credential_id"),
                        rs.getString("agent_id"), rs.getLong("session_generation"),
                        rs.getTimestamp("registration_verified_at") != null),
                agentId, generation, verifiedInstall);
        if (links.size() != 1) return;
        var link = links.get(0);
        if (!link.id().equals(verifiedInstall) || !link.agentId().equals(agentId)
                || link.generation() != generation || !link.verified()) return;
        var source = jdbc.query(CREDENTIALS + "WHERE c.id=? AND c.archived_at IS NULL FOR UPDATE",
                (rs, row) -> appearance(rs), link.credentialId());
        if (source.size() != 1) return;
        // A legacy registration may not have flushed its new JPA Agent row yet.
        agents.flush();
        var value = source.get(0);
        jdbc.update("UPDATE agent SET appearance_icon=?,appearance_color=?,appearance_initialized=TRUE "
                        + "WHERE id=? AND appearance_initialized=FALSE AND EXISTS (SELECT 1 FROM host_identity "
                        + "WHERE agent_id=? AND generation=? AND active=1)", value.icon(), value.color(), agentId, agentId, generation);
    }

    private void requireHost(long actor, String id) {
        if (!hostAcl.canAccess(actor, id)) throw new BusinessException(403, "Host access denied");
    }

    private InventoryAppearance read(String select, long id) {
        return jdbc.query(select, (rs, row) -> appearance(rs), id)
                .stream().findFirst().orElseThrow(InventoryAppearanceService::missing);
    }

    private void writeCredential(long id, InventoryAppearance value) {
        jdbc.update("UPDATE host_credential SET appearance_icon=?,appearance_color=? WHERE id=?", value.icon(), value.color(), id);
    }

    private static InventoryAppearance appearance(ResultSet row) throws SQLException {
        return InventoryAppearance.fromStored(row.getString("appearance_icon"), row.getString("appearance_color"));
    }

    private static BusinessException missing() {
        return new BusinessException(404, "Asset not found");
    }

    private record InstallLink(String id, long credentialId, String agentId, long generation, boolean verified) {}
}
