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
        if (!confirm) throw new BusinessException(400, "EXPLICIT_CONFIRMATION_REQUIRED");
        String target = requireMode(targetMode);
        Agent agent = requireAgent(agentId);
        requireRegistered(agent);
        requireNoWaitingLifecycleSession(agentId);
        var identity = identities.lock(agentId);
        if (!identity.active() || identity.generation() <= 0) {
            throw new BusinessException(409, "AGENT_IDENTITY_NOT_ACTIVE");
        }
        boolean currentlyBound = hasBoundKey(agentId, identity.generation());
        String fromMode = currentlyBound ? "bound" : "legacy";
        if (fromMode.equals(target)) {
            throw new BusinessException(409, "AGENT_ALREADY_IN_TARGET_MODE");
        }
        String serverUrl = serverUrls.requireForInstall();
        requireBoundTransport(serverUrl, "bound".equals(target));
        String operation = "SWITCH_MODE";
        String token = newToken();
        String id = UUID.randomUUID().toString();
        Long generation = identity.generation();
        String secretEncrypted = null;

        if ("legacy".equals(target)) {
            // Online conversion is allowed with an explicit operator warning: the command
            // itself stops the Agent. Rotation invalidates the old bound identity immediately,
            // so the UI must tell the operator that the Agent will briefly disconnect and that
            // an out-of-band SSH/console path is required if the command is not run promptly.
            var rotated = identities.rotate(identity);
            generation = rotated.generation();
            deleteBoundMaterial(agentId);
            audit(actorId, actorName, "AGENT_MODE_SWITCH", id,
                    "bound->legacy generation=" + generation + " agent=" + agentId);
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
        List<String> warnings = new ArrayList<>(warnings(serverUrl, target));
        if ("legacy".equals(target)) {
            warnings.add("BOUND_IDENTITY_REMOVED: the old bound key and generation are invalid immediately");
        }
        return created(id, token, agentId, target, operation, fromMode, generation,
                serverUrl, agent.getHostname(), warnings);
    }

    /** Read-only mode fact used by lifecycle fallbacks; dispatch still enforces the bound key. */
    @Transactional(readOnly = true)
    public boolean isBoundAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) return false;
        var generation = identities.activeGeneration(agentId);
        return generation.isPresent() && hasBoundKey(agentId, generation.getAsLong());
    }

    @Transactional
    public Created createReinstall(String agentId, long actorId, String actorName) {
        Agent agent = requireAgent(agentId);
        requireRegistered(agent);
        requireNoWaitingLifecycleSession(agentId);
        var identity = identities.lock(agentId);
        if (!identity.active() || identity.generation() <= 0) {
            throw new BusinessException(409, "AGENT_IDENTITY_NOT_ACTIVE");
        }
        boolean bound = hasBoundKey(agentId, identity.generation());
        String mode = bound ? "bound" : "legacy";
        String serverUrl = serverUrls.requireForInstall();
        String token = newToken();
        String id = UUID.randomUUID().toString();
        String secretEncrypted = null;
        // An already bound host proves itself with its private key; no enrollment token is needed.
        insertSession(new Session(id, hash(token), agentId, mode, "REINSTALL", mode,
                identity.generation(), serverUrl, agent.getHostname(), "WAITING", actorId,
                secretEncrypted, Instant.now().plus(SESSION_TTL), null, Instant.now(), null, null));
        audit(actorId, actorName, "AGENT_REINSTALL_PREPARED", id,
                mode + " generation=" + identity.generation() + " agent=" + agentId);
        return created(id, token, agentId, mode, "REINSTALL", mode, identity.generation(),
                serverUrl, agent.getHostname(), warnings(serverUrl, mode));
    }

    @Transactional
    public Created createConnectionMigration(String agentId, String targetUrl, boolean confirm,
            long actorId, String actorName) {
        if (!confirm) throw new BusinessException(400, "EXPLICIT_CONFIRMATION_REQUIRED");
        String target = AgentServerUrlService.trimUrl(targetUrl);
        AgentServerUrlService.validateOrigin(target);
        Agent agent = requireAgent(agentId);
        requireRegistered(agent);
        requireNoWaitingLifecycleSession(agentId);
        var identity = identities.lock(agentId);
        if (!identity.active() || identity.generation() <= 0) {
            throw new BusinessException(409, "AGENT_IDENTITY_NOT_ACTIVE");
        }
        String commandBase = serverUrls.requireForInstall();
        boolean bound = hasBoundKey(agentId, identity.generation());
        requireBoundTransport(bound ? target : commandBase, bound);
        String token = newToken();
        String id = UUID.randomUUID().toString();
        String mode = bound ? "bound" : "legacy";
        String operation = bound ? "REBIND" : "MIGRATE_URL";
        Long generation = identity.generation();
        String secretEncrypted = null;

        if (bound) {
            // Managed SSH execution can perform this online; the command stops the Agent
            // and the old key/generation become invalid immediately.
            generation = identities.rotate(identity).generation();
            deleteBoundMaterial(agentId);
            String enrollment = enrollmentTokens.issue(agentId, generation, actorId, Instant.now().plus(ENROLLMENT_TTL));
            secretEncrypted = crypto.encrypt(enrollment);
        }
        insertSession(new Session(id, hash(token), agentId, mode, operation,
                bound ? "bound" : "legacy", generation, target, agent.getHostname(), "WAITING",
                actorId, secretEncrypted, Instant.now().plus(SESSION_TTL), null, Instant.now(), null, null));
        audit(actorId, actorName, "AGENT_CONNECTION_MIGRATION_PREPARED", id,
                mode + "/" + operation + " generation=" + generation
                        + " from=" + commandBase + " to=" + target + " agent=" + agentId);
        List<String> warnings = new ArrayList<>(warnings(target, mode));
        if (bound) {
            warnings.add("BOUND_IDENTITY_REBIND: the old key and server pin are invalid immediately");
        }
        return new Created(id, token, agentId, mode, operation, bound ? "bound" : "legacy",
                generation, target, agent.getHostname(), command(commandBase, token), warnings);
    }

    // ---------- session reads/cancel ----------

    @Transactional
    public List<SessionView> listSessions() {
        return jdbc.query("SELECT * FROM agent_bootstrap_session ORDER BY created_at DESC LIMIT 200",
                (rs, row) -> view(row(rs)));
    }

    @Transactional
    public SessionView status(String agentId, String id) {
        Session session = findById(id);
        if (session == null || !session.agentId().equals(agentId)) {
            throw new BusinessException(404, "BOOTSTRAP_SESSION_NOT_FOUND");
        }
        return view(session);
    }

    @Transactional
    public void cancel(String id, long actorId, String actorName) {
        Session session = findByIdForUpdate(id);
        if (session == null) throw new BusinessException(404, "BOOTSTRAP_SESSION_NOT_FOUND");
        if (!"WAITING".equals(session.status())) {
            throw new BusinessException(409, "BOOTSTRAP_SESSION_NOT_CANCELLABLE");
        }
        Instant now = Instant.now();
        boolean expired = !session.expiresAt().isAfter(now);
        jdbc.update("UPDATE agent_bootstrap_session SET status=?, error=? WHERE id=? AND status='WAITING'",
                expired ? "EXPIRED" : "CANCELLED",
                expired ? "expired before cancellation" : null, id);
        if ("bound".equals(session.mode()) && !hasBoundKey(session.agentId(), generationOrZero(session))) {
            removePendingAgent(session.agentId());
        }
        audit(actorId, actorName, "AGENT_BOOTSTRAP_CANCELLED", id,
                (expired ? "expired" : "cancelled") + " agent=" + session.agentId());
    }

    // ---------- bootstrap endpoints ----------

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumeForLegacyRegistration(String token, String agentId) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID");
        }
        Session session = findByTokenForUpdate(token);
        if (session == null || !"WAITING".equals(session.status()) || !session.expiresAt().isAfter(Instant.now())) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID_OR_EXPIRED");
        }
        if (!"legacy".equals(session.mode()) || !session.agentId().equals(agentId)) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_AGENT_MISMATCH");
        }
        if (!Set.of("INSTALL", "REINSTALL", "SWITCH_MODE", "MIGRATE_URL").contains(session.operation())) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_OPERATION_MISMATCH");
        }
        int consumed = jdbc.update("UPDATE agent_bootstrap_session SET status='CONSUMED', consumed_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND status='WAITING' AND expires_at > CURRENT_TIMESTAMP(6)", session.id());
        if (consumed != 1) throw new BusinessException(401, "BOOTSTRAP_TOKEN_ALREADY_CONSUMED");
    }

    @Transactional
    public BootstrapConfig bootstrapConfig(String token, String arch) {
        Session session = requireWaitingSession(token);
        String normalizedArch = arch == null || arch.isBlank() ? null : arch.trim().toLowerCase(Locale.ROOT);
        if (normalizedArch != null && !Set.of("amd64", "arm64").contains(normalizedArch)) {
            throw new BusinessException(400, "UNSUPPORTED_ARCHITECTURE");
        }
        String enrollmentToken = null;
        String currentServerUrl = serverUrls.requireForInstall();
        if ("bound".equals(session.mode())) {
            var identity = identities.lock(session.agentId());
            long generation = generationOrZero(session);
            if (!identity.active() || identity.generation() != generation || generation <= 0) {
                throw new BusinessException(409, "AGENT_IDENTITY_CHANGED");
            }
            if (!hasBoundKey(session.agentId(), generation)) {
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
                artifactSha, warnings(session.serverUrl(), session.mode()));
    }

    @Transactional
    public Session requireWaitingSession(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID");
        }
        Session session = findByTokenForUpdate(token);
        if (session == null || !"WAITING".equals(session.status()) || !session.expiresAt().isAfter(Instant.now())) {
            throw new BusinessException(401, "BOOTSTRAP_TOKEN_INVALID_OR_EXPIRED");
        }
        return session;
    }

    /** Called by install.sh after a reinstall starts; no credential is issued here. */
    @Transactional
    public void completeReinstallFromInstaller(String token) {
        Session session = requireWaitingSession(token);
        if (!"REINSTALL".equals(session.operation()) || !"bound".equals(session.mode())) return;
        jdbc.update("UPDATE agent_bootstrap_session SET status='COMPLETED', completed_at=CURRENT_TIMESTAMP(6), "
                + "secret_encrypted=NULL WHERE id=? AND status='WAITING'", session.id());
    }

    // ---------- automatic SSH bound install ----------

    /** Returns the material required to write a bound Agent config over SSH, or null for legacy. */
    @Transactional
    public AttemptContext.BoundBootstrap boundDeployMaterial(String sessionId) {
        Session session = findByIdForUpdate(sessionId);
        if (session == null || !"bound".equals(session.mode())) return null;
        if (!"WAITING".equals(session.status()) || !session.expiresAt().isAfter(Instant.now())) {
            throw new IllegalStateException("BOOTSTRAP_SESSION_EXPIRED");
        }
        long generation = generationOrZero(session);
        var identity = identities.lock(session.agentId());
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
        Created created = createInstallSession("bound", credential.getHostName(), "INSTALL", actorId, actorName);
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
                        + "JOIN host_credential c ON c.id=i.credential_id "
                        + "WHERE i.agent_id=? AND i.lifecycle='INSTALLED' AND c.archived_at IS NULL",
                Integer.class, agentId);
        return count != null && count > 0;
    }

    // ---------- expiry sweep ----------

    @Scheduled(fixedDelayString = "${easyshell.agent.bootstrap.sweep-ms:300000}", initialDelayString = "60000")
    @Transactional
    public void expireStale() {
        Instant now = Instant.now();
        var stale = jdbc.query("SELECT id, agent_id, mode, generation FROM agent_bootstrap_session "
                        + "WHERE status='WAITING' AND expires_at <= ? LIMIT 100",
                (rs, row) -> new StaleSession(rs.getString(1), rs.getString(2), rs.getString(3),
                        (Long) rs.getObject(4)), Timestamp.from(now));
        for (StaleSession session : stale) {
            int updated = jdbc.update("UPDATE agent_bootstrap_session SET status='EXPIRED', error='expired' "
                    + "WHERE id=? AND status='WAITING'", session.id());
            if (updated == 1 && "bound".equals(session.mode())
                    && !hasBoundKey(session.agentId(), generationOrZero(session.generation()))) {
                removePendingAgent(session.agentId());
            }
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
        return "curl -fsSL -H '" + TOKEN_HEADER + ": " + token + "' " + baseUrl
                + "/api/v1/agent/bootstrap/install.sh | sudo bash";
    }

    private Agent requireAgent(String agentId) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw new BusinessException(400, "INVALID_AGENT_ID");
        }
        return agents.findById(agentId).orElseThrow(() -> new BusinessException(404, "Agent not found"));
    }

    private static void requireOffline(Agent agent) {
        if (Integer.valueOf(1).equals(agent.getStatus()) && agent.getLastHeartbeat() != null
                && agent.getLastHeartbeat().isAfter(java.time.LocalDateTime.now().minusMinutes(2))) {
            throw new BusinessException(409, "Agent must be offline before this operation");
        }
    }

    private void requireBoundTransport(String serverUrl, boolean bound) {
        if (bound && !allowInsecureHttp && AgentServerUrlService.isPlainHttp(serverUrl)) {
            throw new BusinessException(409, "BOUND_HTTP_DISABLED: enable the documented insecure HTTP option or use HTTPS");
        }
    }

    private void requireNoWaitingLifecycleSession(String agentId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_bootstrap_session "
                + "WHERE agent_id=? AND status='WAITING' AND expires_at > CURRENT_TIMESTAMP(6)",
                Integer.class, agentId);
        if (count != null && count > 0) {
            throw new BusinessException(409, "LIFECYCLE_SESSION_ACTIVE: finish or cancel the waiting lifecycle command first");
        }
    }

    private static void requireRegistered(Agent agent) {
        // Do not reject upgraded hosts whose historical registered_at is null but which
        // have a heartbeat/version. Only a never-connected pending allocation is blocked.
        if (agent.getRegisteredAt() == null && agent.getLastHeartbeat() == null
                && (agent.getAgentVersion() == null || agent.getAgentVersion().isBlank())) {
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
        return new SessionView(session.id(), session.agentId(), session.mode(), session.operation(),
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
                                  String enrollmentToken, String artifactSha256, List<String> warnings) {
        @Override public String toString() {
            return "BootstrapConfig[sessionId=" + sessionId + ", agentId=" + agentId + ", mode=" + mode
                    + ", operation=" + operation + ", generation=" + generation + "]";
        }
    }

    private record Session(String id, String tokenHash, String agentId, String mode, String operation,
                           String fromMode, Long generation, String serverUrl, String hostname, String status,
                           long initiatedBy, String secretEncrypted, Instant expiresAt, Instant consumedAt,
                           Instant createdAt, Instant completedAt, String error) { }

    private record StaleSession(String id, String agentId, String mode, Long generation) { }
}
