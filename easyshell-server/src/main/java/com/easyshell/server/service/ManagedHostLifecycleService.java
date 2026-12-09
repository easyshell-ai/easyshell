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

    public AgentBootstrapService.Created switchMode(String agentId, String targetMode, boolean confirm,
                                                    long actorId, String actorName) {
        return switchMode(agentId, targetMode, confirm, actorId, actorName, null);
    }

    public boolean canSwitchModeAutomatically(String agentId) {
        return modeSwitchTarget(agentId) != null;
    }

    private Managed modeSwitchTarget(String agentId) {
        Managed managed = managed(agentId);
        return managed != null && managed.hasCredential() ? managed : null;
    }

    public AgentBootstrapService.Created switchMode(String agentId, String targetMode, boolean confirm,
                                                    long actorId, String actorName, Boolean expectedAutomatic) {
        Managed managed = modeSwitchTarget(agentId);
        if (expectedAutomatic != null && expectedAutomatic != (managed != null)) {
            throw new BusinessException(409, "MODE_SWITCH_METHOD_CHANGED");
        }
        if (managed == null) return null;
        AgentBootstrapService.Created created = bootstrap.createManagedModeSwitch(agentId, targetMode, confirm,
                actorId, actorName, managed.target());
        return execute(managed, created, actorId, "SWITCH_MODE");
    }

    public AgentBootstrapService.Created migrate(String agentId, String targetUrl, boolean confirm,
                                                  long actorId, String actorName) {
        return migrate(agentId, targetUrl, confirm, actorId, actorName, java.util.function.Supplier::get);
    }

    /**
     * The admission callback creates and binds the bootstrap session before SSH dispatch.
     * The earlier SSH preflight verifies reachability without changing the target.
     */
    public AgentBootstrapService.Created migrate(String agentId, String targetUrl, boolean confirm,
            long actorId, String actorName,
            java.util.function.Function<java.util.function.Supplier<AgentBootstrapService.Created>,
                    AgentBootstrapService.Created> admission) {
        Managed managed = managed(agentId);
        if (managed == null || !managed.hasCredential()) return null;
        if (!confirm) throw new BusinessException(400, "EXPLICIT_CONFIRMATION_REQUIRED");
        String target = AgentServerUrlService.trimUrl(targetUrl);
        AgentServerUrlService.validateOrigin(target);
        var preflight = context(managed, actorId, "MIGRATE_PREFLIGHT");
        try {
            transport.runShell(preflight, AgentInstallScript.checkServerCommand(target), 20_000, managed.hostKey());
        } catch (Exception unavailable) {
            throw new BusinessException(409, "AGENT_MIGRATION_TARGET_UNVERIFIED");
        }
        AgentBootstrapService.Created created = admission.apply(() -> bootstrap.createManagedConnectionMigration(
                agentId, target, confirm, actorId, actorName, managed.target()));
        return execute(managed, created, actorId, "MIGRATE_URL");
    }

    public boolean canMigrateAutomatically(String agentId) {
        return modeSwitchTarget(agentId) != null;
    }

    private AgentBootstrapService.Created execute(Managed managed, AgentBootstrapService.Created created, long actorId,
            String operation) {
        if (created.command() == null || created.command().isBlank()) {
            throw new BusinessException(503, "MANAGED_COMMAND_UNAVAILABLE");
        }
        AttemptContext context = context(managed, actorId, operation);
        boolean transportUncertain = false;
        try {
            // A failed download must not be reported as a successful empty installer run.
            transport.runShell(context, JschHostProvisionTransport.guard(managed.nonce())
                    + " && bash -o pipefail -c '" + created.command().replace("'", "'\"'\"'") + "'",
                    120_000, managed.hostKey());
        } catch (Exception failure) {
            transportUncertain = true;
            log.warn("Managed {} failed for agent {}: {}", operation, created.agentId(), failure.getClass().getSimpleName());
            // The connection can fail after dispatch. Return the existing session so the
            // caller can follow the installer decision or authenticated reconnect.
        }
        String status = bootstrap.status(created.agentId(), created.id()).status();
        return auto(created, transportUncertain && "WAITING".equals(status) ? "UNKNOWN" : status);
    }

    /**
     * Removes the deterministic takeover backup after the replacement is connected.
     * The path is derived from the validated attempt id and must be a root-owned 0700
     * directory (or a root-owned unit file); no other tree is touched.
     */
    public boolean cleanupTakeoverBackup(String agentId, String attemptId, long actorId) {
        if (attemptId == null || !attemptId.matches("[a-f0-9-]{36}")) return false;
        Managed managed = managed(agentId);
        if (managed == null || !managed.hasCredential()) return false;
        AttemptContext context = context(managed, actorId, "CLEANUP_TAKEOVER_BACKUP");
        String backupRoot = "/opt/easyshell.pre-takeover-" + attemptId;
        String backupUnit = "/etc/systemd/system/easyshell-agent.service.pre-takeover-" + attemptId;
        String command = "if test -e " + backupRoot + " || test -L " + backupRoot
                + "; then test -d " + backupRoot + " && test ! -L " + backupRoot
                + " && test \"$(stat -c %u:%a " + backupRoot + ")\" = 0:700"
                + " && rm -rf -- " + backupRoot + "; fi"
                + " && if test -e " + backupUnit + " || test -L " + backupUnit
                + "; then test -f " + backupUnit + " && test ! -L " + backupUnit
                + " && { test \"$(stat -c %u:%a " + backupUnit + ")\" = 0:600"
                + " || test \"$(stat -c %u:%a " + backupUnit + ")\" = 0:644; }"
                + " && unlink -- " + backupUnit + "; fi";
        try {
            transport.runShell(context, JschHostProvisionTransport.guard(managed.nonce()) + " && { " + command + "; }",
                    20_000, managed.hostKey());
            return true;
        } catch (Exception failure) {
            log.warn("Takeover backup cleanup failed for agent {} attempt {}: {}", agentId, attemptId,
                    failure.getClass().getSimpleName());
            return false;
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
                        + "c.target_revision,i.install_nonce,i.host_key_sha256 FROM host_managed_install i JOIN host_credential c "
                        + "ON c.id=i.credential_id WHERE i.agent_id=? AND i.lifecycle='INSTALLED' "
                        + "AND c.archived_at IS NULL AND i.target_revision=c.target_revision "
                        + "ORDER BY i.created_at DESC,i.id DESC LIMIT 2",
                (rs, row) -> new Managed(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                        rs.getInt(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                        String.valueOf(rs.getLong(10)), rs.getString(11), rs.getString(12)), agentId);
        return rows.size() == 1 ? rows.get(0) : null;
    }

    private AgentBootstrapService.Created auto(AgentBootstrapService.Created created, String status) {
        return new AgentBootstrapService.Created(created.id(), created.token(), created.agentId(),
                created.mode(), created.operation(), created.fromMode(), created.generation(),
                created.serverUrl(), created.hostname(), null, created.warnings(), true, status);
    }

    private record Managed(String installId, long revision, long credentialId, String ip, int port,
                           String username, String authType, String passwordEncrypted, String privateKeyEncrypted,
                           String targetRevision, String nonce, String hostKey) {
        boolean hasCredential() {
            String secret = "key".equals(authType) ? privateKeyEncrypted : passwordEncrypted;
            return secret != null && !secret.isBlank() && hostKey != null && !hostKey.isBlank();
        }
        AgentBootstrapService.ManagedTarget target() {
            return new AgentBootstrapService.ManagedTarget(installId, revision, credentialId);
        }
    }
}
