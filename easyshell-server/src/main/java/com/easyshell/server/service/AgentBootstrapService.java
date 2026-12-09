package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.HostCredentialRepository;
import com.easyshell.server.service.provision.AttemptContext;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * One-time install/mode-switch bootstrap sessions.
 *
 * <p>The bearer token is returned exactly once (inside the generated command) and only its
 * SHA-256 digest is persisted. Bound enrollment secrets are AES-GCM encrypted at rest and are
 * never written to audit logs. This service never treats a pending Agent row as online.
 */
@Slf4j
@Service
public class AgentBootstrapService {

    public static final String TOKEN_HEADER = "X-EasyShell-Bootstrap";
    /** Agent registration uses this header; install.sh/config/artifact use TOKEN_HEADER. */
    public static final String REGISTRATION_TOKEN_HEADER = "X-Agent-Bootstrap-Token";
    private static final Duration SESSION_TTL = Duration.ofMinutes(30);
    private static final Duration ENROLLMENT_TTL = Duration.ofMinutes(5);
    private static final Set<String> MODES = Set.of("legacy", "bound");
    private static final String PENDING_MANUAL_COMMAND = "status='WAITING' AND operation IN ('REBIND','REINSTALL') "
            + "AND consumed_at IS NULL AND installer_verified_at IS NULL AND reconnect_verified_at IS NULL";

    private final JdbcTemplate jdbc;
    private final AgentRepository agents;
    private final HostCredentialRepository credentials;
    private final HostIdentityService identities;
    private final AgentEnrollmentTokenService enrollmentTokens;
    private final CryptoUtils crypto;
    private final AgentServerUrlService serverUrls;
    private final AgentBootstrapArtifacts bootstrapArtifacts;
    private final AuditLogService audit;
    private final SecureRandom random = new SecureRandom();

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private AgentConnectionProbe connections;

    @Value("${easyshell.agent.bound.allow-insecure-http:true}")
    private boolean allowInsecureHttp;

    public AgentBootstrapService(JdbcTemplate jdbc, AgentRepository agents, HostCredentialRepository credentials,
            HostIdentityService identities, AgentEnrollmentTokenService enrollmentTokens, CryptoUtils crypto,
            AgentServerUrlService serverUrls, AgentBootstrapArtifacts bootstrapArtifacts, AuditLogService audit) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.credentials = credentials;
        this.identities = identities;
        this.enrollmentTokens = enrollmentTokens;
        this.crypto = crypto;
        this.serverUrls = serverUrls;
        this.bootstrapArtifacts = bootstrapArtifacts;
        this.audit = audit;
    }

    // ---------- user-facing creation ----------

    @Transactional
    public Created createInstallSession(String mode, String hostname, String operation,
            long actorId, String actorName) {
        String normalizedMode = requireMode(mode);
        String normalizedOperation = (operation == null || operation.isBlank()) ? "INSTALL" : operation.trim().toUpperCase(Locale.ROOT);
        if (!"INSTALL".equals(normalizedOperation)) {
            throw new BusinessException(400, "INVALID_OPERATION");
        }
        String normalizedHostname = normalizeHostname(hostname);
        String serverUrl = serverUrls.requireForInstall();
        requireBoundTransport(serverUrl, "bound".equals(normalizedMode));
        String agentId = "ag_" + randomHex(16);
        String token = newToken();
        String id = UUID.randomUUID().toString();
        Long generation = null;
        String secretEncrypted = null;

        if ("bound".equals(normalizedMode)) {
            if (agents.findById(agentId).isPresent()) {
                throw new BusinessException(409, "AGENT_ALREADY_EXISTS");
            }
            Agent pending = new Agent();
            pending.setId(agentId);
            pending.setHostname(normalizedHostname == null ? "pending-" + agentId : normalizedHostname);
            pending.setIp("0.0.0.0");
            pending.setStatus(0);
            // A pending Agent is deliberately offline and has never completed registration:
            // no registeredAt, no heartbeat, no version, no dispatch.
            pending.setRegisteredAt(null);
            agents.save(pending);
            var identity = identities.lock(agentId);
            if (identity.generation() > 0 || identity.active()) {
                throw new BusinessException(409, "AGENT_ALREADY_EXISTS");
            }
            var active = identities.activate(identity);
            generation = active.generation();
            // Automatic SSH bound deployment may take several minutes; use the session TTL
            // for the initial token. Manual bootstrap config fetches issue a short-lived one.
            String enrollment = enrollmentTokens.issue(agentId, generation, actorId, Instant.now().plus(SESSION_TTL));
            secretEncrypted = crypto.encrypt(enrollment);
        } else {
            // Legacy managed install uses the same one-time bootstrap registration primitive as
            // the manual installer instead of writing the platform-wide shared secret.
            secretEncrypted = crypto.encrypt(token);
        }

        insertSession(new Session(id, hash(token), agentId, normalizedMode, normalizedOperation, null,
                generation, serverUrl, normalizedHostname, "WAITING", actorId, secretEncrypted,
                Instant.now().plus(SESSION_TTL), null, Instant.now(), null, null));
        audit(actorId, actorName, "AGENT_BOOTSTRAP_CREATED", id,
                normalizedMode + "/" + normalizedOperation + " agent=" + agentId);
        return created(id, token, agentId, normalizedMode, normalizedOperation, null, generation,
                serverUrl, normalizedHostname, warnings(serverUrl, normalizedMode));
    }

    @Transactional
    public Created createModeSwitch(String agentId, String targetMode, boolean confirm,
            long actorId, String actorName) {
        return modeSwitch(agentId, targetMode, confirm, actorId, actorName, null);
    }

    @Transactional
    public Created createManagedModeSwitch(String agentId, String targetMode, boolean confirm,
            long actorId, String actorName, ManagedTarget target) {
        return modeSwitch(agentId, targetMode, confirm, actorId, actorName, target);
    }

    private Created modeSwitch(String agentId, String targetMode, boolean confirm,
            long actorId, String actorName, ManagedTarget managed) {
        if (!confirm) throw new BusinessException(400, "EXPLICIT_CONFIRMATION_REQUIRED");
        String target = requireMode(targetMode);
        var identity = identities.lock(agentId);
        Agent agent = requireAgent(agentId);
        requireRegistered(agent);
        requireNoWaitingLifecycleSession(agentId);
        if (!identity.active() || identity.generation() <= 0) {
            throw new BusinessException(409, "AGENT_IDENTITY_NOT_ACTIVE");
        }
        boolean currentlyBound = hasBoundIdentity(agentId);
        String fromMode = currentlyBound ? "bound" : "legacy";
        if (fromMode.equals(target)) {
            throw new BusinessException(409, "AGENT_ALREADY_IN_TARGET_MODE");
        }
        String serverUrl = serverUrls.requireForInstall();
        requireBoundTransport(serverUrl, "bound".equals(target));
        // Check the deployment's artifact set before reserving the host or changing its identity.
        bootstrapArtifacts.sha256("amd64");
        String operation = "SWITCH_MODE";
        String token = newToken();
        String id = UUID.randomUUID().toString();
        reserveManagedTarget(agentId, id, managed);
        Long generation = identity.generation();
        String secretEncrypted = null;

        if ("legacy".equals(target)) {
            // Preparing or downloading an installer does not prove that it ran. Cut over
            // only on one-time registration, in the same transaction as the new identity.
            audit(actorId, actorName, "AGENT_MODE_SWITCH", id,
                    "bound->legacy prepared generation=" + generation + " agent=" + agentId);
        } else {
            String enrollment = enrollmentTokens.issue(agentId, generation, actorId, Instant.now().plus(ENROLLMENT_TTL));
            secretEncrypted = crypto.encrypt(enrollment);
            // No identity mutation until the Agent actually binds the new key.
            audit(actorId, actorName, "AGENT_MODE_SWITCH", id,
                    "legacy->bound generation=" + generation + " agent=" + agentId);
        }

        insertSession(new Session(id, hash(token), agentId, target, operation, fromMode,
                generation, serverUrl, agent.getHostname(), "WAITING", actorId, secretEncrypted,
                Instant.now().plus(SESSION_TTL), null, Instant.now(), null, null));
        setReconnectProof(id, token);
        List<String> warnings = new ArrayList<>(warnings(serverUrl, target));
        if ("legacy".equals(target)) {
            warnings.add("BOUND_IDENTITY_REPLACED_ON_REGISTRATION: the old key is retired when the new Agent registers");
        }
        return created(id, token, agentId, target, operation, fromMode, generation,
                serverUrl, agent.getHostname(), warnings);
    }

    /** Read-only mode fact used by lifecycle fallbacks; dispatch still enforces the bound key. */
    @Transactional(readOnly = true)
    public boolean isBoundAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) return false;
        var generation = identities.activeGeneration(agentId);
        return generation.isPresent() && hasBoundIdentity(agentId);
    }

    @Transactional
    public Created createReinstall(String agentId, long actorId, String actorName) {
        var identity = identities.lock(agentId);
        Agent agent = requireAgent(agentId);
        requireRegistered(agent);
        requireNoWaitingLifecycleSession(agentId);
        if (hasManagedSshInstall(agentId)) throw new BusinessException(409, "MANAGED_REINSTALL_CONFIRMATION_REQUIRED");
        if (!identity.active() || identity.generation() <= 0) {
            throw new BusinessException(409, "AGENT_IDENTITY_NOT_ACTIVE");
        }
        boolean bound = hasBoundIdentity(agentId);
        if (bound && !hasBoundKey(agentId, identity.generation())) {
            throw new BusinessException(409, "AGENT_IDENTITY_CHANGED");
        }
        String mode = bound ? "bound" : "legacy";
        String serverUrl = serverUrls.requireForInstall();
        requireBoundTransport(serverUrl, bound);
        String token = newToken();
        String id = UUID.randomUUID().toString();
        String secretEncrypted = null;
        // An already bound host proves itself with its private key; no enrollment token is needed.
        insertSession(new Session(id, hash(token), agentId, mode, "REINSTALL", mode,
                identity.generation(), serverUrl, agent.getHostname(), "WAITING", actorId,
                secretEncrypted, Instant.now().plus(SESSION_TTL), null, Instant.now(), null, null));
        setReconnectProof(id, token);
        audit(actorId, actorName, "AGENT_REINSTALL_PREPARED", id,
                mode + " generation=" + identity.generation() + " agent=" + agentId);
        return created(id, token, agentId, mode, "REINSTALL", mode, identity.generation(),
                serverUrl, agent.getHostname(), warnings(serverUrl, mode));
    }

    @Transactional
    public Created createRecovery(String agentId, long actorId, String actorName) {
        var identity = requireOfflineRecovery(agentId);
        Agent agent = requireAgent(agentId);
        // Old public keys cannot authenticate after rotation. Keep them as a durable
        // bound-only fence, including after a cancelled or expired recovery command.
        boolean bound = hasBoundIdentity(agentId);
        String serverUrl = serverUrls.requireForInstall();
        requireBoundTransport(serverUrl, bound);
        String mode = bound ? "bound" : "legacy";
        String token = newToken();
        String id = UUID.randomUUID().toString();
        reserveManagedTarget(agentId, id, null);
        long generation = rotateForRecovery(identity);
        Instant now = Instant.now();
        insertSession(new Session(id, hash(token), agentId, mode, "REBIND", mode, generation,
                serverUrl, agent.getHostname(), "WAITING", actorId, null, now.plus(SESSION_TTL), null, now, null, null));
        setReconnectProof(id, token);
        audit(actorId, actorName, "AGENT_IDENTITY_RECOVERY", id, mode + " generation=" + generation + " agent=" + agentId);
        return created(id, token, agentId, mode, "REBIND", mode, generation, serverUrl, agent.getHostname(), warnings(serverUrl, mode));
    }

    @Transactional
    public AgentIdentityEnrollmentService.RecoveryResult createRecoveryEnrollment(String agentId, long actorId,
            String actorName) {
        var identity = requireOfflineRecovery(agentId);
        if (!hasBoundIdentity(agentId)) throw new BusinessException(409, "BOUND_RECOVERY_REQUIRED");
        String id = UUID.randomUUID().toString();
        reserveManagedTarget(agentId, id, null);
        long generation = rotateForRecovery(identity);
        Instant now = Instant.now();
        Instant expires = now.plus(SESSION_TTL);
        String enrollment = enrollmentTokens.issue(agentId, generation, actorId, expires);
        var agent = requireAgent(agentId);
        insertSession(new Session(id, hash(newToken()), agentId, "bound", "REBIND_ENROLLMENT", null,
                generation, serverUrls.requireForInstall(), agent.getHostname(), "WAITING", actorId, null,
                expires, null, now, null, null));
        audit(actorId, actorName, "AGENT_IDENTITY_RECOVERY", id, "enrollment generation=" + generation + " agent=" + agentId);
        return new AgentIdentityEnrollmentService.RecoveryResult(agentId, generation, enrollment, expires);
    }

    private HostIdentityService.Identity requireOfflineRecovery(String agentId) {
        var identity = identities.lock(agentId);
        Agent agent = requireAgent(agentId);
        requireRegistered(agent);
        requireNoWaitingLifecycleSession(agentId);
        if (!identity.active() || identity.generation() <= 0) {
            throw new BusinessException(409, "AGENT_IDENTITY_NOT_ACTIVE");
        }
        if (connections != null && connections.isConnected(agentId)) {
            throw new BusinessException(409, "Agent must be offline before identity recovery");
        }
        requireOffline(agent);
        return identity;
    }

    private long rotateForRecovery(HostIdentityService.Identity identity) {
        long generation = identities.rotate(identity).generation();
        // Keep old generation keys as a durable fence against legacy authentication.
        jdbc.update("DELETE FROM agent_key_challenge WHERE agent_id=?", identity.agentId());
        jdbc.update("DELETE FROM agent_enrollment_token WHERE agent_id=?", identity.agentId());
        return generation;
    }

    @Transactional
    public Created createConnectionMigration(String agentId, String targetUrl, boolean confirm,
            long actorId, String actorName) {
        return connectionMigration(agentId, targetUrl, confirm, actorId, actorName, null);
    }

    @Transactional
    public Created createManagedConnectionMigration(String agentId, String targetUrl, boolean confirm,
            long actorId, String actorName, ManagedTarget managed) {
        return connectionMigration(agentId, targetUrl, confirm, actorId, actorName, managed);
    }

    private Created connectionMigration(String agentId, String targetUrl, boolean confirm,
            long actorId, String actorName, ManagedTarget managed) {
        if (!confirm) throw new BusinessException(400, "EXPLICIT_CONFIRMATION_REQUIRED");
        String target = AgentServerUrlService.trimUrl(targetUrl);
        AgentServerUrlService.validateOrigin(target);
        var identity = identities.lock(agentId);
        Agent agent = requireAgent(agentId);
        requireRegistered(agent);
        requireNoWaitingLifecycleSession(agentId);
        if (!identity.active() || identity.generation() <= 0) {
            throw new BusinessException(409, "AGENT_IDENTITY_NOT_ACTIVE");
        }
        String commandBase = serverUrls.requireForInstall();
        boolean bound = hasBoundIdentity(agentId);
        if (bound && !hasBoundKey(agentId, identity.generation())) {
            throw new BusinessException(409, "AGENT_IDENTITY_CHANGED");
        }
        requireBoundTransport(target, bound);
        String token = newToken();
        String id = UUID.randomUUID().toString();
        reserveManagedTarget(agentId, id, managed);
        String mode = bound ? "bound" : "legacy";
        String operation = "MIGRATE_URL";
        Long generation = identity.generation();
        insertSession(new Session(id, hash(token), agentId, mode, operation,
                mode, generation, target, agent.getHostname(), "WAITING",
                actorId, crypto.encrypt(newToken()), Instant.now().plus(SESSION_TTL), null, Instant.now(), null, null));
        setReconnectProof(id, token);
        audit(actorId, actorName, "AGENT_CONNECTION_MIGRATION_PREPARED", id,
                mode + "/" + operation + " generation=" + generation
                        + " from=" + commandBase + " to=" + target + " agent=" + agentId);
        return new Created(id, token, agentId, mode, operation, mode,
                generation, target, agent.getHostname(), command(commandBase, token), warnings(target, mode));
    }

    // ---------- session reads/cancel ----------

    @Transactional
    public List<SessionView> listSessions() {
        return jdbc.query("SELECT * FROM agent_bootstrap_session ORDER BY created_at DESC LIMIT 200",
                (rs, row) -> view(row(rs)));
    }

    @Transactional(readOnly = true)
    public List<SessionView> pendingManualCommands(String agentId) {
        return jdbc.query("SELECT * FROM agent_bootstrap_session WHERE agent_id=? AND "
                        + PENDING_MANUAL_COMMAND + " ORDER BY created_at DESC,id",
                (rs, row) -> view(row(rs)), agentId);
    }

    @Transactional
    public SessionView status(String agentId, String id) {
        Session session = findById(id);
        if (session == null || !session.agentId().equals(agentId)) {
            throw new BusinessException(404, "BOOTSTRAP_SESSION_NOT_FOUND");
        }
        return view(session);
    }

    /** A random value specific to this pending move; no bootstrap credential is sent to the destination. */
    @Transactional(readOnly = true)
    public String migrationProof(String sessionId) {
        Session session = findById(sessionId);
        if (session == null || !"MIGRATE_URL".equals(session.operation()) || !"WAITING".equals(session.status())
                || !session.expiresAt().isAfter(Instant.now()) || session.secretEncrypted() == null) {
            throw new BusinessException(404, "MIGRATION_PROOF_NOT_FOUND");
        }
        String proof = crypto.decrypt(session.secretEncrypted());
        if (!proof.matches("[A-Za-z0-9_-]{43}")) throw new BusinessException(404, "MIGRATION_PROOF_NOT_FOUND");
        return proof;
    }

    @Transactional(readOnly = true)
    public String migrationStatusForInstaller(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw new BusinessException(404, "MIGRATION_NOT_FOUND");
        var matches = jdbc.query("SELECT * FROM agent_bootstrap_session WHERE token_hash=? AND operation='MIGRATE_URL'",
                (rs, row) -> row(rs), hash(token));
        if (matches.size() != 1 || !matches.get(0).expiresAt().isAfter(Instant.now())) {
            throw new BusinessException(404, "MIGRATION_NOT_FOUND");
        }
        return matches.get(0).status();
    }

    @Transactional
    public String failMigrationFromInstaller(String token, boolean settled) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw new BusinessException(404, "MIGRATION_NOT_FOUND");
        var candidates = jdbc.queryForList("SELECT agent_id FROM agent_bootstrap_session WHERE token_hash=? "
                + "AND operation='MIGRATE_URL'", String.class, hash(token));
        if (candidates.size() != 1) throw new BusinessException(404, "MIGRATION_NOT_FOUND");
        identities.lock(candidates.get(0));
        Session session = findByTokenForUpdate(token);
        if (session == null || !"MIGRATE_URL".equals(session.operation()) || !session.expiresAt().isAfter(Instant.now())) {
            throw new BusinessException(404, "MIGRATION_NOT_FOUND");
        }
        jdbc.update("UPDATE agent_bootstrap_session SET status='FAILED',error='AGENT_MIGRATION_FAILED',secret_encrypted=NULL "
                        + "WHERE token_hash=? AND operation='MIGRATE_URL' AND status='WAITING'",
                hash(token));
        String outcome = "WAITING".equals(session.status()) ? "FAILED" : session.status();
        // An installer reporting failure may still be restoring the previous service.
        if (settled && Set.of("FAILED", "CANCELLED").contains(outcome)) releaseManagedTarget(session.id());
        return outcome;
    }

    @Transactional
    public void cancel(String id, long actorId, String actorName) {
        cancel(id, null, actorId, actorName);
    }

    @Transactional
    public void cancelPendingManualCommand(String agentId, String id, long actorId, String actorName) {
        cancel(id, agentId, actorId, actorName);
    }

    private void cancel(String id, String expectedAgentId, long actorId, String actorName) {
        Session candidate = findById(id);
        if (candidate == null || (expectedAgentId != null && !expectedAgentId.equals(candidate.agentId()))) {
            throw new BusinessException(404, "BOOTSTRAP_SESSION_NOT_FOUND");
        }
        identities.lock(candidate.agentId());
        Session session = findByIdForUpdate(id);
        if (session == null) throw new BusinessException(404, "BOOTSTRAP_SESSION_NOT_FOUND");
        if (!"WAITING".equals(session.status())) {
            throw new BusinessException(409, "BOOTSTRAP_SESSION_NOT_CANCELLABLE");
        }
        if ((expectedAgentId != null || Set.of("REBIND", "REINSTALL").contains(session.operation()))
                && jdbc.queryForList("SELECT id FROM agent_bootstrap_session WHERE id=? AND "
                        + PENDING_MANUAL_COMMAND + " FOR UPDATE", id).isEmpty()) {
            throw new BusinessException(409, "BOOTSTRAP_SESSION_NOT_CANCELLABLE");
        }
        Instant now = Instant.now();
        boolean expired = !session.expiresAt().isAfter(now);
        jdbc.update("UPDATE agent_bootstrap_session SET status=?,error=?,secret_encrypted=NULL WHERE id=? AND status='WAITING'",
                expired ? "EXPIRED" : "CANCELLED",
                expired ? "expired before cancellation" : null, id);
        if (Set.of("INSTALL", "SWITCH_MODE", "REBIND", "REBIND_ENROLLMENT").contains(session.operation())
                && "bound".equals(session.mode())) {
            jdbc.update("DELETE FROM agent_enrollment_token WHERE agent_id=? AND generation=? AND consumed_at IS NULL",
                    session.agentId(), session.generation());
        }
        if (Set.of("REBIND", "REBIND_ENROLLMENT").contains(session.operation())) releaseManagedTarget(id);
        if ("INSTALL".equals(session.operation()) && "bound".equals(session.mode())
                && !hasBoundKey(session.agentId(), generationOrZero(session))) {
            removePendingAgent(session.agentId());
        }
        audit(actorId, actorName, "AGENT_BOOTSTRAP_CANCELLED", id,
                (expired ? "expired" : "cancelled") + " agent=" + session.agentId());
    }

    // ---------- bootstrap endpoints ----------

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumeForLegacyRegistration(String token, String agentId) {
        String failure = consumeLegacyToken(token, agentId);
        if (failure != null) throw new BusinessException(401, failure);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void tryConsumeForLegacyRegistration(String token, String agentId) {
        // A stale companion file is expected after a lost registration response. An
        // exception crossing the transaction proxy would roll back the bearer renewal.
        consumeLegacyToken(token, agentId);
    }

    private String consumeLegacyToken(String token, String agentId) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            return "BOOTSTRAP_TOKEN_INVALID";
        }
        var identity = identities.lock(agentId);
        Session session = findByTokenForUpdate(token);
        if (session == null || !"WAITING".equals(session.status()) || session.consumedAt() != null
                || !session.expiresAt().isAfter(Instant.now())) {
            return "BOOTSTRAP_TOKEN_INVALID_OR_EXPIRED";
        }
        if (!"legacy".equals(session.mode()) || !session.agentId().equals(agentId)) {
            return "BOOTSTRAP_TOKEN_AGENT_MISMATCH";
        }
        if (!Set.of("INSTALL", "REINSTALL", "SWITCH_MODE", "REBIND", "MIGRATE_URL").contains(session.operation())) {
            return "BOOTSTRAP_TOKEN_OPERATION_MISMATCH";
        }
        if (!"INSTALL".equals(session.operation())
                && (!identity.active() || identity.generation() != generationOrZero(session))) {
            return "AGENT_IDENTITY_CHANGED";
        }
        Timestamp now = Timestamp.from(Instant.now());
        int consumed = jdbc.update("UPDATE agent_bootstrap_session SET status=?,consumed_at=?,"
                + "secret_encrypted=CASE WHEN operation='INSTALL' THEN NULL ELSE secret_encrypted END "
                + "WHERE id=? AND status='WAITING' AND consumed_at IS NULL AND expires_at > ?",
                "INSTALL".equals(session.operation()) ? "CONSUMED" : "WAITING", now, session.id(), now);
        if (consumed == 1 && "SWITCH_MODE".equals(session.operation()) && "bound".equals(session.fromMode())
                && hasBoundIdentity(agentId)) {
            long generation = identities.rotate(identity).generation();
            deleteBoundMaterial(agentId);
            jdbc.update("UPDATE agent_bootstrap_session SET generation=? WHERE id=?", generation, session.id());
        }
        return consumed == 1 ? null : "BOOTSTRAP_TOKEN_ALREADY_CONSUMED";
    }

    @Transactional
    public BootstrapConfig bootstrapConfig(String token, String arch) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID");
        }
        var candidates = jdbc.query("SELECT agent_id FROM agent_bootstrap_session WHERE token_hash=?",
                (rs, row) -> rs.getString(1), hash(token));
        if (candidates.isEmpty()) throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID_OR_EXPIRED");
        var identity = identities.lock(candidates.get(0));
        Session session = requireWaitingSessionLocked(token);
        requireInstallerNotAcknowledged(session.id());
        String normalizedArch = arch == null || arch.isBlank() ? null : arch.trim().toLowerCase(Locale.ROOT);
        if (normalizedArch != null && !Set.of("amd64", "arm64").contains(normalizedArch)) {
            throw new BusinessException(400, "UNSUPPORTED_ARCHITECTURE");
        }
        String enrollmentToken = null;
        String currentServerUrl = serverUrls.requireForInstall();
        if (!"INSTALL".equals(session.operation())
                && (!identity.active() || identity.generation() != generationOrZero(session))) {
            throw new BusinessException(409, "AGENT_IDENTITY_CHANGED");
        }
        if ("bound".equals(session.mode())) {
            long generation = generationOrZero(session);
            if (!identity.active() || identity.generation() != generation || generation <= 0) {
                throw new BusinessException(409, "AGENT_IDENTITY_CHANGED");
            }
            if (!hasBoundKey(session.agentId(), generation)) {
                if (Set.of("MIGRATE_URL", "REINSTALL").contains(session.operation()))
                    throw new BusinessException(409, "AGENT_IDENTITY_CHANGED");
                // Re-issue on every config fetch: the enrollment token itself is short-lived,
                // while the bootstrap session keeps its 30-minute install window.
                enrollmentToken = enrollmentTokens.issue(session.agentId(), generation,
                        session.initiatedBy(), Instant.now().plus(ENROLLMENT_TTL));
                jdbc.update("UPDATE agent_bootstrap_session SET secret_encrypted=? WHERE id=?",
                        crypto.encrypt(enrollmentToken), session.id());
            }
        }
        boolean allowInsecure = AgentServerUrlService.isPlainHttp(session.serverUrl()) && allowInsecureHttp;
        String artifactSha = normalizedArch == null ? null : bootstrapArtifacts.sha256(normalizedArch);
        return new BootstrapConfig(session.id(), session.agentId(), session.mode(), session.operation(),
                session.fromMode(), session.generation(), session.serverUrl(), currentServerUrl,
                session.hostname(), session.expiresAt(), allowInsecure, enrollmentToken,
                artifactSha, "MIGRATE_URL".equals(session.operation()) ? migrationProof(session.id()) : null,
                warnings(session.serverUrl(), session.mode()));
    }

    @Transactional
    public Session requireWaitingSession(String token) {
        Session session = lockWaitingSession(token);
        requireInstallerNotAcknowledged(session.id());
        return session;
    }

    private void requireInstallerNotAcknowledged(String id) {
        var acknowledged = jdbc.queryForList("SELECT id FROM agent_bootstrap_session "
                + "WHERE id=? AND installer_verified_at IS NOT NULL FOR UPDATE", id);
        if (!acknowledged.isEmpty()) throw new BusinessException(409, "INSTALLER_ALREADY_APPLIED");
    }

    private Session lockWaitingSession(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID");
        }
        var candidates = jdbc.query("SELECT agent_id FROM agent_bootstrap_session WHERE token_hash=?",
                (rs, row) -> rs.getString(1), hash(token));
        if (candidates.isEmpty()) throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID_OR_EXPIRED");
        var identity = identities.lock(candidates.get(0));
        Session session = requireWaitingSessionLocked(token);
        if (!"INSTALL".equals(session.operation())
                && (!identity.active() || identity.generation() != generationOrZero(session))) {
            throw new BusinessException(409, "AGENT_IDENTITY_CHANGED");
        }
        return session;
    }

    private Session requireWaitingSessionLocked(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID");
        }
        Session session = findByTokenForUpdate(token);
        if (session == null || !"WAITING".equals(session.status()) || !session.expiresAt().isAfter(Instant.now())) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID_OR_EXPIRED");
        }
        return session;
    }

    /** Local service verification is one gate; only authenticated proof can satisfy the other. */
    @Transactional
    public void recordInstallerVerification(String token, InstallerHashes hashes) {
        Session session = lockWaitingSession(token);
        if ("INSTALL".equals(session.operation())) return;
        Integer managed = jdbc.queryForObject("SELECT COUNT(*) FROM host_credential WHERE lifecycle_session_id=?",
                Integer.class, session.id());
        boolean hasManagedTarget = managed != null && managed > 0;
        if (hasManagedTarget && (hashes == null || !hashes.valid())) {
            throw new BusinessException(409, "MANAGED_INSTALL_HASHES_UNAVAILABLE");
        }
        if (hasManagedTarget && lockedHashTarget(session, hashes) == null) {
            throw new BusinessException(409, "MANAGED_INSTALL_FENCED");
        }
        jdbc.update("UPDATE agent_bootstrap_session SET installer_verified_at=CURRENT_TIMESTAMP(6),secret_encrypted=? "
                        + "WHERE id=? AND reconnect_proof_sha256 IS NOT NULL AND installer_verified_at IS NULL",
                hasManagedTarget ? crypto.encrypt(hashes.binary() + ":" + hashes.config() + ":" + hashes.unit()) : null,
                session.id());
        reconcileBootstrap(session.agentId(), generationOrZero(session), session.mode());
    }

    private String lockedHashTarget(Session session, InstallerHashes hashes) {
        var credentials = jdbc.queryForList("SELECT id,target_revision FROM host_credential WHERE lifecycle_session_id=? "
                + "AND active_attempt_id IS NULL AND archived_at IS NULL FOR UPDATE", session.id());
        if (credentials.size() != 1 || hashes == null || !hashes.valid()) return null;
        var credential = credentials.get(0);
        var installs = jdbc.queryForList("SELECT id FROM host_managed_install WHERE agent_id=? AND credential_id=? "
                + "AND target_revision=? AND lifecycle='INSTALLED' AND unit_sha256=? FOR UPDATE", String.class, session.agentId(),
                credential.get("id"), credential.get("target_revision"), hashes.unit());
        return installs.size() == 1 ? installs.get(0) : null;
    }

    public record InstallerHashes(String binary, String config, String unit) {
        boolean valid() { return digest(binary) && digest(config) && digest(unit); }
        private static boolean digest(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void acceptAuthenticatedReconnect(String agentId, long generation, String mode, String proof) {
        if (proof != null && proof.matches("[a-f0-9]{64}")) {
            jdbc.update("UPDATE agent_bootstrap_session SET reconnect_verified_at=COALESCE(reconnect_verified_at,"
                    + "CURRENT_TIMESTAMP(6)) WHERE agent_id=? AND generation=? AND mode=? "
                    + "AND reconnect_proof_sha256=? AND status='WAITING' AND expires_at>?",
                    agentId, generation, mode, hash(proof), Timestamp.from(Instant.now()));
        }
        reconcileBootstrap(agentId, generation, mode);
    }

    private void reconcileBootstrap(String agentId, long generation, String mode) {
        var ready = jdbc.query("SELECT * FROM agent_bootstrap_session WHERE agent_id=? AND generation=? AND mode=? "
                + "AND status='WAITING' AND expires_at>? "
                + "AND ((mode='bound' AND operation IN ('INSTALL','REBIND_ENROLLMENT')) "
                + "OR (installer_verified_at IS NOT NULL AND reconnect_verified_at IS NOT NULL)) FOR UPDATE",
                (rs, row) -> row(rs), agentId, generation, mode, Timestamp.from(Instant.now()));
        for (Session session : ready) {
            if (Set.of("REBIND", "SWITCH_MODE", "MIGRATE_URL", "REINSTALL").contains(session.operation())
                    && session.secretEncrypted() != null) {
                String[] hashes = crypto.decrypt(session.secretEncrypted()).split(":", -1);
                if (hashes.length != 3) continue;
                String install = lockedHashTarget(session, new InstallerHashes(hashes[0], hashes[1], hashes[2]));
                if (install == null) continue;
                jdbc.update("UPDATE host_managed_install SET binary_sha256=?,config_sha256=?,revision=revision+1,"
                        + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=?", hashes[0], hashes[1], install);
            }
            jdbc.update("UPDATE agent_bootstrap_session SET status='COMPLETED',completed_at=CURRENT_TIMESTAMP(6),"
                    + "secret_encrypted=NULL WHERE id=? AND status='WAITING'", session.id());
            releaseManagedTarget(session.id());
        }
    }

    private void setReconnectProof(String id, String token) {
        jdbc.update("UPDATE agent_bootstrap_session SET reconnect_proof_sha256=? WHERE id=?", hash(hash(token)), id);
    }

    /** A platform-wide secret must not replace the per-host recovery credential after rotation. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void rejectSharedSecretAfterRotation(String agentId, long generation) {
        if (generation <= 1) return;
        var rotations = jdbc.queryForList("SELECT id FROM agent_bootstrap_session WHERE agent_id=? AND generation=? "
                + "AND mode='legacy' AND operation IN ('REBIND','SWITCH_MODE') FOR UPDATE", agentId, generation);
        if (!rotations.isEmpty()) throw new BusinessException(403, "AGENT_RECOVERY_CREDENTIAL_REQUIRED");
    }

    // ---------- automatic SSH bound install ----------

    /** Returns the material required to write a bound Agent config over SSH, or null for legacy. */
    @Transactional
    public AttemptContext.BoundBootstrap boundDeployMaterial(String sessionId) {
        Session candidate = findById(sessionId);
        if (candidate == null || !"bound".equals(candidate.mode())) return null;
        var identity = identities.lock(candidate.agentId());
        Session session = findByIdForUpdate(sessionId);
        if (session == null || !"bound".equals(session.mode())) return null;
        if (!"WAITING".equals(session.status()) || !session.expiresAt().isAfter(Instant.now())) {
            throw new IllegalStateException("BOOTSTRAP_SESSION_EXPIRED");
        }
        long generation = generationOrZero(session);
        if (!identity.active() || identity.generation() != generation || generation <= 0) {
            throw new IllegalStateException("AGENT_IDENTITY_CHANGED");
        }
        String enrollmentToken = null;
        if (!hasBoundKey(session.agentId(), generation)) {
            enrollmentToken = enrollmentTokens.issue(session.agentId(), generation,
                    session.initiatedBy(), Instant.now().plus(ENROLLMENT_TTL));
            jdbc.update("UPDATE agent_bootstrap_session SET secret_encrypted=? WHERE id=?",
                    crypto.encrypt(enrollmentToken), session.id());
        }
        boolean allowInsecure = AgentServerUrlService.isPlainHttp(session.serverUrl()) && allowInsecureHttp;
        return new AttemptContext.BoundBootstrap(session.id(), session.agentId(), generation,
                enrollmentToken, session.serverUrl(), allowInsecure);
    }

    /** One-time legacy bootstrap material for managed SSH installs; never persisted in clear. */
    @Transactional
    public AttemptContext.LegacyBootstrap legacyDeployMaterial(String sessionId) {
        Session candidate = findById(sessionId);
        if (candidate == null || !"legacy".equals(candidate.mode())) return null;
        identities.lock(candidate.agentId());
        Session session = findByIdForUpdate(sessionId);
        if (session == null || !"legacy".equals(session.mode())) return null;
        if (!"WAITING".equals(session.status()) || !session.expiresAt().isAfter(Instant.now())) {
            throw new IllegalStateException("BOOTSTRAP_SESSION_EXPIRED");
        }
        if (session.secretEncrypted() == null || session.secretEncrypted().isBlank()) {
            throw new IllegalStateException("LEGACY_BOOTSTRAP_TOKEN_MISSING");
        }
        return new AttemptContext.LegacyBootstrap(session.id(), session.agentId(),
                crypto.decrypt(session.secretEncrypted()), session.serverUrl());
    }

    /** Non-secret bound marker for managed reinstall/uninstall attempts that never rebuild config. */
    @Transactional(readOnly = true)
    public AttemptContext.BoundBootstrap boundDeployMarker(String sessionId) {
        Session session = findById(sessionId);
        if (session == null || !"bound".equals(session.mode())) return null;
        boolean allowInsecure = AgentServerUrlService.isPlainHttp(session.serverUrl()) && allowInsecureHttp;
        return new AttemptContext.BoundBootstrap(session.id(), session.agentId(),
                generationOrZero(session), null, session.serverUrl(), allowInsecure);
    }

    @Transactional
    public String ensureBoundDeploySession(Long credentialId, long actorId, String actorName) {
        var credential = credentials.findById(credentialId)
                .orElseThrow(() -> new BusinessException(404, "TARGET_NOT_FOUND"));
        String existingId = credential.getBootstrapSessionId();
        if (existingId == null || existingId.isBlank()) return null;
        Session existing = findById(existingId);
        if (existing != null) {
            identities.lock(existing.agentId());
            existing = findByIdForUpdate(existingId);
        }
        if (existing != null && "WAITING".equals(existing.status()) && existing.expiresAt().isAfter(Instant.now())) {
            return existing.id();
        }
        if (existing != null && "bound".equals(existing.mode())
                && hasBoundKey(existing.agentId(), generationOrZero(existing))) {
            throw new BusinessException(409, "BOUND_INSTALL_ALREADY_COMPLETED");
        }
        if (existing != null) {
            jdbc.update("UPDATE agent_bootstrap_session SET status='EXPIRED', error='replaced before retry' "
                    + "WHERE id=? AND status='WAITING'", existing.id());
            if ("bound".equals(existing.mode()) && !hasBoundKey(existing.agentId(), generationOrZero(existing))) {
                removePendingAgent(existing.agentId());
            }
        }
        String mode = existing != null && ("legacy".equals(existing.mode()) || "bound".equals(existing.mode()))
                ? existing.mode() : "bound";
        Created created = createInstallSession(mode, credential.getHostName(), "INSTALL", actorId, actorName);
        credential.setBootstrapSessionId(created.id());
        credentials.save(credential);
        return created.id();
    }

    public boolean allowInsecureHttp() {
        return allowInsecureHttp;
    }

    /** Managed SSH installs keep the existing confirmation-based reinstall path. */
    public boolean hasManagedSshInstall(String agentId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM host_managed_install i "
                        + "WHERE i.agent_id=? AND i.lifecycle IN ('PREPARED','INSTALLED','OPERATING','UNKNOWN')",
                Integer.class, agentId);
        return count != null && count > 0;
    }

    // ---------- expiry sweep ----------

    @Scheduled(fixedDelayString = "${easyshell.agent.bootstrap.sweep-ms:300000}", initialDelayString = "60000")
    @Transactional
    public void expireStale() {
        Instant now = Instant.now();
        var stale = jdbc.query("SELECT id,agent_id,mode,generation,operation FROM agent_bootstrap_session "
                        + "WHERE expires_at<=? AND (status='WAITING' OR id IN "
                        + "(SELECT lifecycle_session_id FROM host_credential WHERE lifecycle_session_id IS NOT NULL)) "
                        + "ORDER BY agent_id,id LIMIT 100",
                (rs, row) -> new StaleSession(rs.getString(1), rs.getString(2), rs.getString(3),
                        (Long) rs.getObject(4), rs.getString(5)), Timestamp.from(now));
        for (StaleSession session : stale) {
            identities.lock(session.agentId());
            int updated = jdbc.update("UPDATE agent_bootstrap_session SET status='EXPIRED', error='expired',secret_encrypted=NULL "
                    + "WHERE id=? AND status='WAITING'", session.id());
            if (updated == 1 && "bound".equals(session.mode())) {
                jdbc.update("DELETE FROM agent_enrollment_token WHERE agent_id=? AND generation=? AND consumed_at IS NULL",
                        session.agentId(), session.generation());
            }
            if (updated == 1 && "INSTALL".equals(session.operation()) && "bound".equals(session.mode())
                    && !hasBoundKey(session.agentId(), generationOrZero(session.generation()))) {
                removePendingAgent(session.agentId());
            }
            releaseManagedTarget(session.id());
        }
    }

    // ---------- internals ----------

    private Created created(String id, String token, String agentId, String mode, String operation,
            String fromMode, Long generation, String serverUrl, String hostname, List<String> warnings) {
        String base = serverUrl;
        if (!"INSTALL".equals(operation)) {
            base = serverUrls.requireForInstall();
        }
        return new Created(id, token, agentId, mode, operation, fromMode, generation, serverUrl,
                hostname, command(base, token), warnings);
    }

    private String command(String baseUrl, String token) {
        return "curl -q -fsS --connect-timeout 5 --max-time 20 -H '" + TOKEN_HEADER + ": " + token + "' " + baseUrl
                + "/api/v1/agent/bootstrap/install.sh | sudo bash";
    }

    private Agent requireAgent(String agentId) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw new BusinessException(400, "INVALID_AGENT_ID");
        }
        return agents.findById(agentId).orElseThrow(() -> new BusinessException(404, "Agent not found"));
    }

    private static void requireOffline(Agent agent) {
        Long age = agent.getLastHeartbeatAgeSeconds();
        if ((age != null && age < 120) || (age == null && Integer.valueOf(1).equals(agent.getStatus()))) {
            throw new BusinessException(409, "Agent must be offline before this operation");
        }
    }

    public record ManagedTarget(String installId, long revision, long credentialId) { }

    private void reserveManagedTarget(String agentId, String sessionId, ManagedTarget expected) {
        var installs = jdbc.queryForList("SELECT i.id,i.revision,i.credential_id,i.target_revision,i.lifecycle "
                + "FROM host_managed_install i WHERE i.agent_id=? "
                + "AND i.lifecycle IN ('PREPARED','INSTALLED','OPERATING','UNKNOWN')", agentId);
        if (installs.isEmpty() && expected == null) return;
        if (installs.size() != 1) throw new BusinessException(409, "PROVEN_MANAGED_INSTALL_REQUIRED");
        var install = installs.get(0);
        long credential = ((Number) install.get("credential_id")).longValue();
        if (!"INSTALLED".equals(install.get("lifecycle")) || (expected != null &&
                (!expected.installId().equals(install.get("id")) || expected.credentialId() != credential
                        || expected.revision() != ((Number) install.get("revision")).longValue()))) {
            throw new BusinessException(409, "CONFIRMATION_TARGET_CHANGED");
        }
        int reserved = jdbc.update("UPDATE host_credential SET lifecycle_session_id=? WHERE id=? "
                + "AND archived_at IS NULL AND target_revision=? AND active_attempt_id IS NULL "
                + "AND lifecycle_session_id IS NULL", sessionId, credential, install.get("target_revision"));
        if (reserved != 1) throw new BusinessException(409, "PROVISION_ALREADY_ACTIVE");
    }

    private void releaseManagedTarget(String id) {
        jdbc.update("UPDATE host_credential SET lifecycle_session_id=NULL WHERE lifecycle_session_id=?", id);
    }


    private void requireBoundTransport(String serverUrl, boolean bound) {
        if (bound && !allowInsecureHttp && AgentServerUrlService.isPlainHttp(serverUrl)) {
            throw new BusinessException(409, "BOUND_HTTP_DISABLED: enable the documented insecure HTTP option or use HTTPS");
        }
    }

    private void requireNoWaitingLifecycleSession(String agentId) {
        // Bind the cutoff like expires_at on INSERT, using the same JDBC timezone conversion.
        var waiting = jdbc.queryForList("SELECT id FROM agent_bootstrap_session "
                + "WHERE agent_id=? AND status='WAITING' AND expires_at > ? FOR UPDATE",
                agentId, Timestamp.from(Instant.now()));
        if (!waiting.isEmpty()) {
            throw new BusinessException(409, "LIFECYCLE_SESSION_ACTIVE: finish or cancel the waiting lifecycle command first");
        }
    }

    private static void requireRegistered(Agent agent) {
        if (!Agent.hasRegistrationEvidence(agent.getRegisteredAt() != null, agent.getLastHeartbeat() != null,
                agent.getAgentVersion())) {
            throw new BusinessException(409, "AGENT_NOT_REGISTERED: complete the pending install session first");
        }
    }

    private static String requireMode(String mode) {
        String normalized = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        if (!MODES.contains(normalized)) throw new BusinessException(400, "INVALID_AGENT_MODE");
        return normalized;
    }

    private static String normalizeHostname(String hostname) {
        if (hostname == null || hostname.isBlank()) return null;
        String value = hostname.trim();
        if (value.length() > 128 || value.contains("\n") || value.contains("\r")) {
            throw new BusinessException(400, "INVALID_HOSTNAME");
        }
        return value;
    }

    private boolean hasBoundKey(String agentId, long generation) {
        if (generation <= 0) return false;
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id=? AND generation=?",
                Integer.class, agentId, generation);
        return count != null && count > 0;
    }

    private boolean hasBoundIdentity(String agentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM agent_bound_key WHERE agent_id=?)", Boolean.class, agentId));
    }

    private void deleteBoundMaterial(String agentId) {
        jdbc.update("DELETE FROM agent_bound_key WHERE agent_id=?", agentId);
        jdbc.update("DELETE FROM agent_key_challenge WHERE agent_id=?", agentId);
        jdbc.update("DELETE FROM agent_enrollment_token WHERE agent_id=?", agentId);
    }

    private void removePendingAgent(String agentId) {
        // Serialize against bind/registration: a bind that wins the identity lock must
        // prevent cancellation/expiry from deleting the Agent after the key was committed.
        var identity = identities.lock(agentId);
        if (identity.active() && hasBoundKey(agentId, identity.generation())) return;
        var rows = jdbc.query("SELECT status, last_heartbeat, agent_version FROM agent WHERE id=?",
                (rs, row) -> new Object[]{rs.getInt(1), rs.getTimestamp(2), rs.getString(3)}, agentId);
        if (rows.size() != 1) return;
        Object[] row = rows.get(0);
        if (((Number) row[0]).intValue() == 1 || row[1] != null || row[2] != null) return;
        if (hasBoundKey(agentId, activeGeneration(agentId))) return;
        jdbc.update("DELETE FROM agent_enrollment_token WHERE agent_id=?", agentId);
        jdbc.update("DELETE FROM agent_key_challenge WHERE agent_id=?", agentId);
        jdbc.update("DELETE FROM agent_bound_key WHERE agent_id=?", agentId);
        jdbc.update("DELETE FROM agent_config_override WHERE agent_id=?", agentId);
        jdbc.update("DELETE FROM agent WHERE id=? AND status=0 AND last_heartbeat IS NULL AND agent_version IS NULL",
                agentId);
        jdbc.update("DELETE FROM host_identity WHERE agent_id=?", agentId);
    }

    private long activeGeneration(String agentId) {
        var rows = jdbc.query("SELECT generation FROM host_identity WHERE agent_id=? AND active=1",
                (rs, row) -> rs.getLong(1), agentId);
        return rows.size() == 1 ? rows.get(0) : 0L;
    }

    private Session findByTokenForUpdate(String token) {
        var rows = jdbc.query("SELECT * FROM agent_bootstrap_session WHERE token_hash=? FOR UPDATE",
                (rs, row) -> row(rs), hash(token));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Session findById(String id) {
        var rows = jdbc.query("SELECT * FROM agent_bootstrap_session WHERE id=?", (rs, row) -> row(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Session findByIdForUpdate(String id) {
        var rows = jdbc.query("SELECT * FROM agent_bootstrap_session WHERE id=? FOR UPDATE",
                (rs, row) -> row(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void insertSession(Session session) {
        jdbc.update("INSERT INTO agent_bootstrap_session(id, token_hash, agent_id, mode, operation, from_mode, "
                        + "generation, server_url, hostname, status, initiated_by, secret_encrypted, expires_at, "
                        + "consumed_at, created_at, completed_at, error) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                session.id(), session.tokenHash(), session.agentId(), session.mode(), session.operation(),
                session.fromMode(), session.generation(), session.serverUrl(), session.hostname(),
                session.status(), session.initiatedBy(), session.secretEncrypted(),
                Timestamp.from(session.expiresAt()), session.consumedAt() == null ? null : Timestamp.from(session.consumedAt()),
                Timestamp.from(session.createdAt()),
                session.completedAt() == null ? null : Timestamp.from(session.completedAt()), session.error());
    }

    private Session row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp consumed = rs.getTimestamp("consumed_at");
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp completed = rs.getTimestamp("completed_at");
        Long generation = rs.getObject("generation") == null ? null
                : ((Number) rs.getObject("generation")).longValue();
        return new Session(rs.getString("id"), rs.getString("token_hash"), rs.getString("agent_id"),
                rs.getString("mode"), rs.getString("operation"), rs.getString("from_mode"), generation,
                rs.getString("server_url"), rs.getString("hostname"), rs.getString("status"),
                rs.getLong("initiated_by"), rs.getString("secret_encrypted"),
                rs.getTimestamp("expires_at").toInstant(),
                consumed == null ? null : consumed.toInstant(),
                created == null ? Instant.now() : created.toInstant(),
                completed == null ? null : completed.toInstant(), rs.getString("error"));
    }

    private static long generationOrZero(Session session) {
        return session.generation() == null ? 0L : session.generation();
    }

    private static long generationOrZero(Long generation) {
        return generation == null ? 0L : generation;
    }

    private List<String> warnings(String serverUrl, String mode) {
        List<String> warnings = new ArrayList<>();
        if (AgentServerUrlService.isPlainHttp(serverUrl)) {
            warnings.add("HTTP_TRANSPORT_INSECURE: the Agent connection is not encrypted; use HTTPS where possible");
            if ("bound".equals(mode)) {
                warnings.add("BOUND_HTTP_INSECURE: identity pinning remains active but traffic and first bind can be intercepted");
            }
        }
        return warnings;
    }

    private void audit(long actorId, String actorName, String action, String resourceId, String detail) {
        try {
            audit.logSync(actorId, actorName == null || actorName.isBlank() ? "system" : actorName,
                    action, "agent_bootstrap_session", resourceId, detail, null, "success");
        } catch (RuntimeException failure) {
            log.warn("Agent lifecycle audit failed for {}: {}", action, failure.getClass().getSimpleName());
            throw failure;
        }
    }

    private String newToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String randomHex(int bytes) {
        byte[] data = new byte[bytes];
        new SecureRandom().nextBytes(data);
        return HexFormat.of().formatHex(data);
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 unavailable", missing);
        }
    }

    private SessionView view(Session session) {
        String status = session.status();
        if ("WAITING".equals(status) && !session.expiresAt().isAfter(Instant.now())) status = "EXPIRED";
        String operation = "REBIND_ENROLLMENT".equals(session.operation()) ? "REBIND" : session.operation();
        return new SessionView(session.id(), session.agentId(), session.mode(), operation,
                session.fromMode(), status, session.serverUrl(), session.hostname(), session.expiresAt(),
                session.createdAt(), session.error(), session.generation());
    }

    // ---------- public result types ----------

    public record Created(String id, @JsonIgnore String token, String agentId, String mode, String operation,
                          String fromMode, Long generation, String serverUrl, String hostname,
                          String command, List<String> warnings, boolean autoExecuted, String executionStatus) {
        /** Backward-compatible constructor for command-only results. */
        public Created(String id, String token, String agentId, String mode, String operation,
                       String fromMode, Long generation, String serverUrl, String hostname,
                       String command, List<String> warnings) {
            this(id, token, agentId, mode, operation, fromMode, generation, serverUrl, hostname,
                    command, warnings, false, null);
        }

        @Override public String toString() {
            return "Created[id=" + id + ", agentId=" + agentId + ", mode=" + mode
                    + ", operation=" + operation + ", autoExecuted=" + autoExecuted + "]";
        }
    }

    public record SessionView(String id, String agentId, String mode, String operation, String fromMode,
                              String status, String serverUrl, String hostname, Instant expiresAt,
                              Instant createdAt, String error, Long generation) { }

    public record BootstrapConfig(String sessionId, String agentId, String mode, String operation,
                                  String fromMode, Long generation, String serverUrl, String bootstrapServerUrl,
                                  String hostname, Instant expiresAt, boolean allowInsecureHttp,
                                  String enrollmentToken, String artifactSha256, String migrationProof, List<String> warnings) {
        @Override public String toString() {
            return "BootstrapConfig[sessionId=" + sessionId + ", agentId=" + agentId + ", mode=" + mode
                    + ", operation=" + operation + ", generation=" + generation + "]";
        }
    }

    private record Session(String id, String tokenHash, String agentId, String mode, String operation,
                           String fromMode, Long generation, String serverUrl, String hostname, String status,
                           long initiatedBy, String secretEncrypted, Instant expiresAt, Instant consumedAt,
                           Instant createdAt, Instant completedAt, String error) { }

    private record StaleSession(String id, String agentId, String mode, Long generation, String operation) { }
}
