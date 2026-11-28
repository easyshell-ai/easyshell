package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.provision.AttemptContext;
import com.easyshell.server.service.provision.HostProvisionSettings;
import com.easyshell.server.service.provision.JschHostProvisionTransport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Automatically executes lifecycle commands over the managed SSH channel created by the
 * first host deployment. Manual-only hosts have no proven credential link and keep the
 * explicit command path.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ManagedHostLifecycleService {

    private final JdbcTemplate jdbc;
    private final HostProvisionSettings provisionSettings;
    private final JschHostProvisionTransport transport;
    private final AgentBootstrapService bootstrap;

    public AgentBootstrapService.Created reinstall(String agentId, long actorId, String actorName) {
        Managed managed = managed(agentId);
        if (managed == null) return null;
        AgentBootstrapService.Created created = bootstrap.createReinstall(agentId, actorId, actorName);
        execute(managed, created, actorId, "REINSTALL");
        return auto(created, "COMPLETED");
    }

    public AgentBootstrapService.Created switchMode(String agentId, String targetMode, boolean confirm,
                                                    long actorId, String actorName) {
        Managed managed = managed(agentId);
        if (managed == null) return null;
        AgentBootstrapService.Created created = bootstrap.createModeSwitch(agentId, targetMode, confirm,
                actorId, actorName);
        execute(managed, created, actorId, "SWITCH_MODE");
        return auto(created, "COMPLETED");
    }

    public AgentBootstrapService.Created migrate(String agentId, String targetUrl, boolean confirm,
                                                 long actorId, String actorName) {
        Managed managed = managed(agentId);
        if (managed == null) return null;
        AgentBootstrapService.Created created = bootstrap.createConnectionMigration(agentId, targetUrl, confirm,
                actorId, actorName);
        execute(managed, created, actorId, "MIGRATE_URL");
        return auto(created, "COMPLETED");
    }

    private void execute(Managed managed, AgentBootstrapService.Created created, long actorId, String operation) {
        if (created.command() == null || created.command().isBlank()) {
            throw new BusinessException(503, "MANAGED_COMMAND_UNAVAILABLE");
        }
        AttemptContext context = context(managed, actorId, operation);
        try {
            transport.runShell(context, created.command(), 120_000);
            updateInstallHashes(managed, context);
        } catch (BusinessException failure) {
            throw failure;
        } catch (Exception failure) {
            log.warn("Managed {} failed for agent {}: {}", operation, created.agentId(), failure.getClass().getSimpleName());
            throw new BusinessException(502, "MANAGED_AUTO_EXECUTION_FAILED: " + operation);
        }
    }

    private void updateInstallHashes(Managed managed, AttemptContext context) {
        try {
            String output = transport.runShell(context,
                    "sha256sum /opt/easyshell/configs/agent.yaml /etc/systemd/system/easyshell-agent.service", 20_000);
            String config = null;
            String unit = null;
            for (String line : output.lines().toList()) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 2 || !parts[0].matches("[a-f0-9]{64}")) continue;
                if (parts[1].equals("/opt/easyshell/configs/agent.yaml")) config = parts[0];
                if (parts[1].equals("/etc/systemd/system/easyshell-agent.service")) unit = parts[0];
            }
            if (config == null || unit == null) {
                log.warn("Managed install hashes unavailable after lifecycle command for {}", managed.credentialId());
                return;
            }
            int changed = jdbc.update("UPDATE host_managed_install SET config_sha256=?,unit_sha256=?,"
                            + "revision=revision+1,updated_at=CURRENT_TIMESTAMP(6) "
                            + "WHERE id=? AND revision=? AND lifecycle='INSTALLED'",
                    config, unit, managed.installId(), managed.revision());
            if (changed != 1) log.warn("Managed install record changed while updating {}", managed.credentialId());
        } catch (Exception failure) {
            log.warn("Managed install proof refresh failed for {}: {}", managed.credentialId(),
                    failure.getClass().getSimpleName());
        }
    }

    private AttemptContext context(Managed managed, long actorId, String operation) {
        String secret = "key".equals(managed.authType())
                ? managed.privateKeyEncrypted() : managed.passwordEncrypted();
        if (secret == null || secret.isBlank()) throw new BusinessException(503, "MANAGED_SSH_CREDENTIAL_UNAVAILABLE");
        HostProvisionSettings.Snapshot settings;
        try {
            settings = provisionSettings.freeze();
        } catch (RuntimeException unavailable) {
            throw new BusinessException(503, "MANAGED_SSH_TRUST_UNAVAILABLE");
        }
        return new AttemptContext(UUID.randomUUID().toString(), "auto-" + UUID.randomUUID(), operation,
                managed.credentialId(), actorId, managed.ip(), managed.port(), managed.username(),
                managed.authType(), secret, managed.targetRevision(), Instant.now().plusSeconds(240),
                settings, stage -> { }, change -> { }, null);
    }

    private Managed managed(String agentId) {
        if (agentId == null || agentId.isBlank()) return null;
        List<Managed> rows = jdbc.query("SELECT i.id install_id,i.revision,c.id credential_id,c.ip,c.ssh_port,"
                        + "c.ssh_username,c.auth_type,c.ssh_password_encrypted,c.ssh_private_key_encrypted,"
                        + "c.target_revision FROM host_managed_install i JOIN host_credential c "
                        + "ON c.id=i.credential_id WHERE i.agent_id=? AND i.lifecycle='INSTALLED' "
                        + "AND c.archived_at IS NULL ORDER BY i.created_at DESC,i.id DESC LIMIT 1",
                (rs, row) -> new Managed(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                        rs.getInt(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                        String.valueOf(rs.getLong(10))), agentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private AgentBootstrapService.Created auto(AgentBootstrapService.Created created, String status) {
        return new AgentBootstrapService.Created(created.id(), created.token(), created.agentId(),
                created.mode(), created.operation(), created.fromMode(), created.generation(),
                created.serverUrl(), created.hostname(), created.command(), created.warnings(), true, status);
    }

    private record Managed(String installId, long revision, long credentialId, String ip, int port,
                           String username, String authType, String passwordEncrypted, String privateKeyEncrypted,
                           String targetRevision) { }
}
