package com.easyshell.server.service;

import com.easyshell.server.common.exception.ActiveTasksException;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.easyshell.server.model.dto.HostActionRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.HostActionVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.AgentCredentialContext;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Durable, at-most-once host lifecycle actions (restart Agent, reboot host, shut down host).
 *
 * <p>The row is committed before the WebSocket frame is written, so a crash or transport
 * timeout can only leave QUEUED/UNKNOWN, never silently replay an action. UNKNOWN is final
 * until the Agent itself proves otherwise through a fenced {@code host_action_result}.</p>
 */
@Slf4j
@Service
public class HostActionService {

    public static final String RESTART_AGENT = "RESTART_AGENT";
    public static final String REBOOT_HOST = "REBOOT_HOST";
    public static final String SHUTDOWN_HOST = "SHUTDOWN_HOST";
    private static final Set<String> ACTIONS = Set.of(RESTART_AGENT, REBOOT_HOST, SHUTDOWN_HOST);
    private static final Set<String> RESULT_STATUSES = Set.of("ACCEPTED", "COMPLETED", "FAILED");
    private static final Pattern ACTION_ID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final int MAX_ERROR_CHARS = 512;
    private static final long OBSERVATION_WINDOW_SECONDS = 15 * 60;
    private static final long RESTART_TOLERANCE_SECONDS = 60;
    private static final long REBOOT_TOLERANCE_SECONDS = 30;

    private static final RowMapper<HostActionVO> ROW = (rs, row) -> new HostActionVO(
            rs.getString("id"),
            rs.getString("agent_id"),
            rs.getLong("generation"),
            rs.getString("action"),
            rs.getString("status"),
            rs.getObject("requested_by") == null ? null : rs.getLong("requested_by"),
            rs.getString("reason"),
            local(rs.getTimestamp("created_at")),
            local(rs.getTimestamp("sent_at")),
            local(rs.getTimestamp("completed_at")),
            rs.getString("error"));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate resultTransaction;
    private final LiteUserAccess users;
    private final AgentRepository agents;
    private final HostIdentityService identities;
    private final AgentCredentialGate credentialGate;
    private final AgentWebSocketHandler socket;
    private final AuditLogService audit;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.service.ChatNotificationService notifications;

    public HostActionService(JdbcTemplate jdbc, PlatformTransactionManager manager, LiteUserAccess users,
                              AgentRepository agents, HostIdentityService identities,
                              AgentWebSocketHandler socket, AuditLogService audit, ObjectMapper json,
                              AgentCredentialGate credentialGate) {
        this.jdbc = jdbc;
        this.users = users;
        this.agents = agents;
        this.identities = identities;
        this.credentialGate = credentialGate;
        this.socket = socket;
        this.audit = audit;
        this.json = json;
        this.tx = new TransactionTemplate(manager);
        // The row must be durable before the frame can leave the process.
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        // WebSocket results already hold the identity lock. Reuse its connection and keep
        // the result and synchronous audit atomic, including for callers without a transaction.
        this.resultTransaction = new TransactionTemplate(manager);
        this.resultTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public HostActionVO request(String agentId, HostActionRequest request, ActiveUser actor) {
        return request(agentId, request, actor, id -> { });
    }

    /** The provided fence/reference runs under the identity lock before the frame may leave. */
    public HostActionVO request(String agentId, HostActionRequest request, ActiveUser actor,
                                java.util.function.Consumer<String> reserveReceipt) {
        var user = users.requireActive(actor == null ? null : actor.id());
        if (agentId == null || agentId.isBlank() || agentId.length() > 64) {
            throw new BusinessException(400, "INVALID_AGENT_ID", "Invalid agent id");
        }
        String action = action(request);
        Long expectedGeneration = request.getExpectedGeneration();
        if (expectedGeneration == null || expectedGeneration <= 0) {
            throw new BusinessException(400, "HOST_GENERATION_REQUIRED", "Reviewed host generation required");
        }
        boolean force = Boolean.TRUE.equals(request.getForce());
        String reason = reason(request.getReason());
        String id = UUID.randomUUID().toString();
        LocalDateTime createdAt = LocalDateTime.now();

        HostActionVO queued = tx.execute(status -> {
            var identity = identities.lock(agentId);
            if (!identity.active() || identity.generation() <= 0) {
                throw new BusinessException(409, "AGENT_IDENTITY_INACTIVE",
                        "Agent identity is not active; recovery or reinstall is required");
            }
            if (!agentId.equals(identity.agentId()) || identity.generation() != expectedGeneration) {
                throw new BusinessException(409, "HOST_GENERATION_CHANGED", "Reviewed host identity changed");
            }
            users.requireActive(user.getId());
            Agent agent = agents.findById(agentId)
                    .orElseThrow(() -> new BusinessException(404, "AGENT_NOT_FOUND", "Agent not found"));
            if (!agentId.equals(agent.getId())) {
                throw new BusinessException(409, "HOST_GENERATION_CHANGED", "Reviewed host identity changed");
            }
            if (!socket.isAgentConnected(agentId)) {
                throw new BusinessException(409, "AGENT_OFFLINE", "Agent is offline");
            }
            requireCapability(agent, action);
            long activeJobs = activeJobs(agentId);
            if (activeJobs > 0 && !force) throw new ActiveTasksException(activeJobs);

            reserveReceipt.accept(id);
            jdbc.update("INSERT INTO host_action(id,agent_id,generation,action,status,requested_by,reason,"
                            + "created_at,sent_at,completed_at,error) VALUES(?,?,?,?,?,?,?,?,NULL,NULL,NULL)",
                    id, agentId, identity.generation(), action, "QUEUED", user.getId(), reason,
                    Timestamp.valueOf(createdAt));
            audit.logSync(user.getId(), user.getUsername(), "HOST_ACTION_REQUESTED", "host_action", id,
                    "action=" + action + ",force=" + force, null, "success");
            return new HostActionVO(id, agentId, identity.generation(), action, "QUEUED", user.getId(),
                    reason, createdAt, null, null, null);
        });

        // Fencing re-checks the live identity/generation/session; a retired identity or replaced
        // connection yields NOT_SENT and the durable row becomes FAILED without any retry.
        AgentWebSocketHandler.HostActionSendOutcome outcome = socket.sendHostAction(
                agentId, id, action, queued.generation());
        tx.executeWithoutResult(status -> recordSendOutcome(queued, user, outcome));
        return find(id).orElse(queued);
    }

    private void recordSendOutcome(HostActionVO queued, User user,
                                   AgentWebSocketHandler.HostActionSendOutcome outcome) {
        int changed;
        String status;
        String result;
        // created_at is written from LocalDateTime.now(); every later timestamp must use the
        // same clock. Mixing SQL CURRENT_TIMESTAMP made sent_at appear eight hours earlier
        // on a non-UTC database and broke the timeout sweep's comparison.
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        if (outcome == AgentWebSocketHandler.HostActionSendOutcome.SENT) {
            status = "SENT";
            result = "success";
            changed = jdbc.update("UPDATE host_action SET status='SENT',sent_at=? "
                    + "WHERE id=? AND status='QUEUED'", now, queued.id());
        } else if (outcome == AgentWebSocketHandler.HostActionSendOutcome.NOT_SENT) {
            status = "FAILED";
            result = "failed";
            changed = jdbc.update("UPDATE host_action SET status='FAILED',completed_at=?,"
                    + "error='SEND_FAILED' WHERE id=? AND status='QUEUED'", now, queued.id());
        } else {
            status = "UNKNOWN";
            result = "failed";
            changed = jdbc.update("UPDATE host_action SET status='UNKNOWN',sent_at=?,"
                    + "error='SEND_OUTCOME_UNKNOWN' WHERE id=? AND status='QUEUED'", now, queued.id());
        }
        if (changed > 0) {
            if (notifications != null) {
                String target = agents.findById(queued.agentId()).map(a -> a.getHostname() == null ? a.getId() : a.getHostname()).orElse(queued.agentId());
                notifications.hostOperation(user.getId(), "HOST_ACTION",
                        "action=" + queued.action() + " target=" + target + " status=" + status,
                        "host-action:" + queued.id(),
                        "host-action:" + queued.id());
            }
            // The frame may already be on the wire. An audit outage must not roll back the
            // durable send outcome or invite a duplicate action on retry.
            try {
                audit.logSync(user.getId(), user.getUsername(), "HOST_ACTION_RESULT", "host_action",
                        queued.id(), "action=" + queued.action() + ",status=" + status, null, result);
            } catch (RuntimeException auditFailure) {
                log.warn("Host action audit deferred for {}", queued.id());
            }
        }
    }

    /** Stale non-terminal rows become UNKNOWN; no action is ever re-sent by this sweep. */
    @Scheduled(fixedDelay = 60000)
    public void expireUnresolvedActions() {
        try {
            LocalDateTime now = LocalDateTime.now();
            jdbc.update("UPDATE host_action SET status='UNKNOWN', "
                    + "completed_at=COALESCE(completed_at,?), "
                    + "error=COALESCE(error,'RESULT_TIMEOUT') "
                    + "WHERE status IN ('QUEUED','SENT','ACCEPTED') "
                    + "AND created_at < ?",
                    Timestamp.valueOf(now), Timestamp.valueOf(now.minusMinutes(10)));
        } catch (RuntimeException unavailable) {
            log.warn("Host action timeout sweep deferred");
        }
    }

    /**
     * A successful RESTART_AGENT or REBOOT_HOST is proven by the Agent reconnecting with the
     * same identity. The acknowledgement frame can be lost when the Agent exits to restart;
     * the reconnect is the authoritative success signal. SHUTDOWN_HOST never reconnects.
     */
    public void agentReconnected(String agentId, long generation) {
        // A reconnect is not proof that a process/host restart completed. The Agent reports
        // process and host uptime in its next heartbeat; only those observations may close a
        // pending action. Keep this hook for call-site compatibility.
    }

    /** Called after heartbeat commit. An older observation cannot authorize a new generation. */
    public void observeHeartbeat(AgentCredentialContext credential, AgentService.HeartbeatObservation observation) {
        boolean processRestart = couldProveRestart(observation.processUptimeSeconds(), RESTART_TOLERANCE_SECONDS);
        boolean hostReboot = couldProveRestart(observation.hostUptimeSeconds(), REBOOT_TOLERANCE_SECONDS);
        if (!processRestart && !hostReboot) return;
        try {
            tx.executeWithoutResult(status -> {
                var current = credentialGate.lockCurrent(credential);
                if (current.generation() != observation.generation()) return;
                if (hostReboot) {
                    completeObservedActions(current, REBOOT_HOST, observation.observedAt(),
                            observation.hostUptimeSeconds(), REBOOT_TOLERANCE_SECONDS);
                }
                if (processRestart) {
                    completeObservedActions(current, RESTART_AGENT, observation.observedAt(),
                            observation.processUptimeSeconds(), RESTART_TOLERANCE_SECONDS);
                }
            });
        } catch (BusinessException staleCredential) {
            log.debug("Host action heartbeat reconciliation skipped for an outdated credential: {}", credential.agentId());
        } catch (RuntimeException unavailable) {
            log.warn("Host action heartbeat reconciliation deferred for {}: {}",
                    credential.agentId(), unavailable.getClass().getSimpleName());
        }
    }

    private static boolean couldProveRestart(Long uptimeSeconds, long toleranceSeconds) {
        return uptimeSeconds != null && uptimeSeconds >= 0
                && uptimeSeconds <= OBSERVATION_WINDOW_SECONDS + toleranceSeconds;
    }

    private void completeObservedActions(HostIdentityService.Identity identity, String action,
                                         LocalDateTime observedAt, long uptimeSeconds, long toleranceSeconds) {
        LocalDateTime earliest = observedAt.minusSeconds(OBSERVATION_WINDOW_SECONDS);
        // Apply the previous start-time tolerance without accepting actions sent after this heartbeat.
        LocalDateTime latest = observedAt.minusSeconds(Math.max(0L, uptimeSeconds - toleranceSeconds));
        var rows = jdbc.query("SELECT id,requested_by FROM host_action "
                        + "WHERE agent_id=? AND generation=? AND action=? "
                        + "AND status IN ('SENT','ACCEPTED') AND sent_at BETWEEN ? AND ?",
                (rs, row) -> new PendingAction(rs.getString("id"), rs.getLong("requested_by")),
                identity.agentId(), identity.generation(), action,
                Timestamp.valueOf(earliest), Timestamp.valueOf(latest));
        for (PendingAction row : rows) completeFromObservation(row, identity.agentId(), identity.generation(), action);
    }

    private record PendingAction(String id, long requestedBy) { }

    private void completeFromObservation(PendingAction row, String agentId, long generation, String action) {
        int changed = jdbc.update("UPDATE host_action SET status='COMPLETED',completed_at=?,error=NULL "
                        + "WHERE id=? AND agent_id=? AND generation=? AND status IN ('SENT','ACCEPTED')",
                Timestamp.valueOf(LocalDateTime.now()), row.id(), agentId, generation);
        if (changed == 0) return;
        if (notifications != null) {
            String target = agents.findById(agentId).map(a -> a.getHostname() == null ? a.getId() : a.getHostname()).orElse(agentId);
            notifications.hostOperation(row.requestedBy(), "HOST_ACTION",
                    "action=" + action + " target=" + target + " status=COMPLETED",
                    "host-action:" + row.id(),
                    "host-action:" + agentId + ":" + row.id());
        }
        try {
            audit.logSync(row.requestedBy(), username(row.requestedBy()), "HOST_ACTION_RESULT",
                    "host_action", row.id(), "action=" + action + ",status=COMPLETED", null, "success");
        } catch (RuntimeException auditFailure) {
            log.warn("Host action observation audit deferred for {}", row.id());
        }
    }

    public List<HostActionVO> list(String agentId, int limit, ActiveUser actor) {
        users.requireActive(actor == null ? null : actor.id());
        if (agentId == null || agentId.isBlank() || agentId.length() > 64) {
            throw new BusinessException(400, "INVALID_AGENT_ID", "Invalid agent id");
        }
        if (limit < 1 || limit > 100) {
            throw new BusinessException(400, "INVALID_LIMIT", "limit must be between 1 and 100");
        }
        return jdbc.query("SELECT id,agent_id,generation,action,status,requested_by,reason,created_at,"
                        + "sent_at,completed_at,error FROM host_action WHERE agent_id=? "
                        + "ORDER BY created_at DESC,id DESC LIMIT ?",
                ROW, agentId, limit);
    }

    /**
     * Applies an Agent acknowledgement only to the same agent and frozen generation.
     * Invalid, stale, duplicate or downgrade frames are ignored; they never create a resend.
     */
    public boolean applyResult(String agentId, long generation, String actionId,
                               String status, String detail) {
        if (agentId == null || agentId.isBlank() || agentId.length() > 64
                || actionId == null || !ACTION_ID.matcher(actionId).matches()) {
            log.warn("Ignoring malformed host_action_result from agent {}", agentId);
            return false;
        }
        String next = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!RESULT_STATUSES.contains(next)) {
            log.warn("Ignoring host_action_result {} with invalid status from agent {}", actionId, agentId);
            return false;
        }
        String error = "FAILED".equals(next) ? boundedError(detail) : null;
        // SEND_FAILED is reserved for the platform's proof that no frame was sent.
        final String resultError = "SEND_FAILED".equals(error) ? "Agent reported: SEND_FAILED" : error;
        Boolean applied = resultTransaction.execute(txStatus -> {
            // Use the current row even if the fence already established a repeatable-read snapshot.
            var rows = jdbc.query("SELECT action,status,requested_by FROM host_action "
                            + "WHERE id=? AND agent_id=? AND generation=? FOR UPDATE",
                    (rs, row) -> new ResultRow(rs.getString("action"), rs.getString("status"),
                            rs.getLong("requested_by")), actionId, agentId, generation);
            if (rows.isEmpty()) {
                log.warn("Ignoring host_action_result for unknown action {}", actionId);
                return false;
            }
            ResultRow row = rows.get(0);
            if (!allowed(row.status(), next)) return false;
            LocalDateTime completedAt = "ACCEPTED".equals(next) ? null : LocalDateTime.now();
            int changed = jdbc.update("UPDATE host_action SET status=?,completed_at=?,error=? "
                            + "WHERE id=? AND agent_id=? AND generation=? AND status=?",
                    next, completedAt == null ? null : Timestamp.valueOf(completedAt), resultError,
                    actionId, agentId, generation, row.status());
            if (changed == 0) return false;
            audit.logSync(row.requestedBy(), username(row.requestedBy()), "HOST_ACTION_RESULT",
                    "host_action", actionId, "action=" + row.action() + ",status=" + next, null,
                    "FAILED".equals(next) ? "failed" : "success");
            return true;
        });
        return Boolean.TRUE.equals(applied);
    }

    private Optional<HostActionVO> find(String id) {
        return jdbc.query("SELECT id,agent_id,generation,action,status,requested_by,reason,created_at,"
                + "sent_at,completed_at,error FROM host_action WHERE id=?", ROW, id).stream().findFirst();
    }

    private long activeJobs(String agentId) {
        Number count = jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE agent_id=? AND status IN (0,1)",
                Number.class, agentId);
        return count == null ? 0 : count.longValue();
    }

    private void requireCapability(Agent agent, String action) {
        String raw = agent.getRuntimeJson();
        // Fail closed: without runtime metadata there is no proof that the Agent understands
        // host_action at all. Accepting it only creates a row that can never reach a terminal
        // state. The UI already hides these actions for the same reason.
        if (raw == null || raw.isBlank()) throw upgradeRequired(action);
        AgentRuntimeReport runtime;
        try {
            runtime = json.readValue(raw, AgentRuntimeReport.class);
        } catch (Exception unreadable) {
            throw upgradeRequired(action);
        }
        if (runtime == null) throw upgradeRequired(action);
        Integer protocol = runtime.getProtocolVersion();
        if (protocol != null && protocol < 1) throw upgradeRequired(action);
        List<String> capabilities = runtime.getCapabilities();
        // An Agent that has not advertised capabilities may be an older binary that does not
        // understand the host_action frame at all. Do not create a durable action that can
        // only time out; require an explicit upgrade instead.
        if (capabilities == null || capabilities.isEmpty()) throw upgradeRequired(action);
        String required = RESTART_AGENT.equals(action) ? "restart_agent" : "host_power";
        if (!capabilities.contains(required)) throw upgradeRequired(action);
    }

    /** Share the exact Agent capability and live connection checks with batch preview. */
    public void requireAgentRestartAvailable(Agent agent) {
        if (!socket.isAgentConnected(agent.getId())) {
            throw new BusinessException(409, "AGENT_OFFLINE", "Agent is offline");
        }
        requireCapability(agent, RESTART_AGENT);
    }

    private static BusinessException upgradeRequired(String action) {
        return new BusinessException(409, "AGENT_UPGRADE_REQUIRED",
                "Agent does not advertise capability required for " + action);
    }

    private static String action(HostActionRequest request) {
        if (request == null || request.getAction() == null || request.getAction().isBlank()) {
            throw new BusinessException(400, "INVALID_HOST_ACTION", "action is required");
        }
        if (!Boolean.TRUE.equals(request.getConfirm())) {
            throw new BusinessException(400, "CONFIRMATION_REQUIRED", "confirm must be true");
        }
        String action = request.getAction().trim().toUpperCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            throw new BusinessException(400, "INVALID_HOST_ACTION", "Unsupported host action");
        }
        return action;
    }

    private static String reason(String reason) {
        if (reason == null) return null;
        String trimmed = reason.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.length() > 512) {
            throw new BusinessException(400, "INVALID_REASON", "reason must be at most 512 characters");
        }
        return trimmed;
    }

    private static String boundedError(String detail) {
        if (detail == null) return "AGENT_REPORTED_FAILURE";
        StringBuilder clean = new StringBuilder(Math.min(detail.length(), MAX_ERROR_CHARS));
        for (int index = 0; index < detail.length() && clean.length() < MAX_ERROR_CHARS; index++) {
            char value = detail.charAt(index);
            clean.append(Character.isISOControl(value) && value != '\t' ? ' ' : value);
        }
        String text = clean.toString().trim();
        return text.isEmpty() ? "AGENT_REPORTED_FAILURE" : text;
    }

    private String username(long userId) {
        var names = jdbc.query("SELECT username FROM sys_user WHERE id=?",
                (rs, row) -> rs.getString(1), userId);
        return names.isEmpty() ? "agent" : names.get(0);
    }

    private static boolean allowed(String current, String next) {
        if ("COMPLETED".equals(current) || "FAILED".equals(current)) return false;
        if (next.equals(current)) return false;
        if ("ACCEPTED".equals(next)) {
            return "QUEUED".equals(current) || "SENT".equals(current) || "UNKNOWN".equals(current);
        }
        return "QUEUED".equals(current) || "SENT".equals(current)
                || "ACCEPTED".equals(current) || "UNKNOWN".equals(current);
    }

    private static LocalDateTime local(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }

    private record ResultRow(String action, String status, long requestedBy) { }
    private record ReconcileRow(String id, String action, long requestedBy) { }
}
