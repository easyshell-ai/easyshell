package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Durable outbox for background sub-agent terminal notifications (aligned with OpenCode v2
 * {@code subagent-report.ts} + {@code subagent-completion.ts}).
 *
 * <ul>
 *   <li>Only terminal statuses ({@code COMPLETED}, {@code FAILED}, {@code CANCELLED}) are recorded.
 *       {@code WAITING_INPUT}, {@code UNKNOWN}, and shutdown {@code INTERRUPTED} never emit reports.</li>
 *   <li>{@code UNIQUE(child_run_id)} guarantees one stable {@code notification_id} per child run;
 *       repeat delivery or restart replay only completes inbox admission and never re-runs the child
 *       or delivers twice.</li>
 *   <li>When the parent session is actively running with an {@code OPEN} steer gate, the synthetic
 *       {@code <background-result>} is admitted as a {@code steer} row for the next model boundary;
 *       otherwise it enters the parent {@code queue} and wakes the single dispatcher without starting
 *       a second concurrent parent run.</li>
 * </ul>
 */
@Service
public class SubagentTerminalNotificationService {
    private static final Logger log = LoggerFactory.getLogger(SubagentTerminalNotificationService.class);
    private static final Set<String> TERMINAL_STATUSES = Set.of("COMPLETED", "FAILED", "CANCELLED");
    private static final int MAX_RESULT_CHARS = 16_000;
    private static final String NO_TEXT = "Subagent completed without a text response.";

    private final JdbcTemplate jdbc;
    private final AiChatSessionRepository sessions;
    private final AiChatQueueRepository queue;
    private final SessionDeliveryGate gate;
    private final AiChatRuns runs;
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private AiChatQueueService queueService;
    private volatile boolean schemaWarningLogged;

    @Autowired(required = false)
    public void setQueueService(@org.springframework.context.annotation.Lazy AiChatQueueService queueService) {
        this.queueService = queueService;
    }

    public SubagentTerminalNotificationService(
            JdbcTemplate jdbc,
            AiChatSessionRepository sessions,
            AiChatQueueRepository queue,
            SessionDeliveryGate gate,
            AiChatRuns runs,
            SensitiveDataFilter filter,
            ObjectMapper json,
            PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.queue = queue;
        this.gate = gate;
        this.runs = runs;
        this.filter = filter;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Notification(
            String notificationId,
            String parentSessionId,
            String childSessionId,
            String childRunId,
            long userId,
            String sourceIp,
            String agentName,
            String description,
            String terminalStatus,
            String resultBody,
            String state,
            Long queueItemId) { }

    /** Record terminal outcome for a child session (used by resumed child finalizers). */
    public String recordAndDeliverForChildSession(String childSessionId, String childRunId,
                                                  String status, String content, Long userId, String sourceIp) {
        if (childSessionId == null || childRunId == null || !isTerminal(status)) return null;
        var childOpt = sessions.findById(childSessionId);
        if (childOpt.isEmpty()) return null;
        AiChatSession child = childOpt.get();
        if (child.getParentSessionId() == null || child.getParentSessionId().isBlank()) return null;
        Long actorId = userId != null ? userId : child.getUserId();
        if (actorId == null || actorId <= 0) return null;
        return recordAndDeliver(
                child.getParentSessionId(),
                child.getId(),
                childRunId,
                actorId,
                sourceIp,
                child.getAgentName() == null || child.getAgentName().isBlank() ? "subagent" : child.getAgentName(),
                child.getTitle() == null || child.getTitle().isBlank() ? "subagent task" : child.getTitle(),
                status,
                content);
    }

    /** Idempotently records one terminal report for {@code childRunId} and delivers it to parent inbox. */
    public String recordAndDeliver(String parentSessionId, String childSessionId, String childRunId,
                                   long userId, String sourceIp, String agentName, String description,
                                   String status, String content) {
        String normalizedStatus = normalizeTerminalStatus(status);
        if (normalizedStatus == null || parentSessionId == null || parentSessionId.isBlank()
                || childSessionId == null || childSessionId.isBlank()
                || childRunId == null || childRunId.isBlank()) {
            return null;
        }
        String notificationId = record(parentSessionId, childSessionId, childRunId, userId, sourceIp,
                agentName, description, normalizedStatus, content);
        if (notificationId != null) {
            deliverPending(notificationId);
        }
        return notificationId;
    }

    /** Persists at most one outbox row per {@code childRunId}. Returns the stable {@code notificationId}. */
    public String record(String parentSessionId, String childSessionId, String childRunId,
                         long userId, String sourceIp, String agentName, String description,
                         String status, String content) {
        String normalizedStatus = normalizeTerminalStatus(status);
        if (normalizedStatus == null) return null;
        String safeAgent = trim(filter.filter(agentName == null || agentName.isBlank() ? "subagent" : agentName), 64);
        String safeDesc = trim(filter.filter(description == null || description.isBlank() ? safeAgent : description), 255);
        String body = formatBody(normalizedStatus, content);
        String candidateId = "subnotif_" + UUID.randomUUID().toString().replace("-", "");

        return transaction.execute(tx -> {
            Optional<Notification> existing = findByChildRunId(childRunId);
            if (existing.isPresent()) return existing.get().notificationId();
            try {
                jdbc.update("INSERT INTO ai_chat_subagent_notification "
                                + "(notification_id, parent_session_id, child_session_id, child_run_id, user_id, "
                                + "source_ip, agent_name, description, terminal_status, result_body, state) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,'PENDING')",
                        candidateId, parentSessionId, childSessionId, childRunId, userId,
                        trim(sourceIp, 64), safeAgent, safeDesc, normalizedStatus, body);
                return candidateId;
            } catch (DataIntegrityViolationException duplicate) {
                return findByChildRunId(childRunId).map(Notification::notificationId).orElse(null);
            }
        });
    }

    /**
     * Atomically admits a PENDING notification into the parent session inbox once.
     * Returns true if delivered in this call; false if already delivered, discarded, or deferred.
     */
    public boolean deliverPending(String notificationId) {
        if (notificationId == null || notificationId.isBlank()) return false;
        Boolean delivered = transaction.execute(tx -> {
            List<Notification> rows = jdbc.query(
                    "SELECT * FROM ai_chat_subagent_notification WHERE notification_id=? FOR UPDATE",
                    this::map, notificationId);
            if (rows.isEmpty()) return false;
            Notification row = rows.get(0);
            if (!"PENDING".equals(row.state()) || row.queueItemId() != null) return false;

            SessionDeliveryGate.Decision decision;
            try {
                decision = gate.evaluateLocked(row.parentSessionId());
            } catch (RuntimeException missingParent) {
                jdbc.update("UPDATE ai_chat_subagent_notification SET state='DISCARDED', delivered_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE notification_id=? AND state='PENDING'", notificationId);
                return false;
            }
            AiChatSession parent = decision.session();
            if (parent == null || parent.getArchivedAt() != null || parent.getParentSessionId() != null) {
                jdbc.update("UPDATE ai_chat_subagent_notification SET state='DISCARDED', delivered_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE notification_id=? AND state='PENDING'", notificationId);
                return false;
            }
            try {
                AiSessionAccess.requireUserWritable(parent);
                AiSessionAccess.requireLegacyWritable(parent);
            } catch (RuntimeException rejected) {
                jdbc.update("UPDATE ai_chat_subagent_notification SET state='DISCARDED', delivered_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE notification_id=? AND state='PENDING'", notificationId);
                return false;
            }

            AiChatRequest request = buildParentRequest(row, parent);
            String requestJson;
            try {
                requestJson = json.writeValueAsString(request);
            } catch (Exception invalid) {
                log.warn("SUBAGENT_NOTIFICATION_ENCODE_FAILED notificationId={} exception={}",
                        notificationId, invalid.getClass().getSimpleName());
                return false;
            }

            String delivery = decision.canSteer()
                    ? AiChatQueueRepository.DELIVERY_STEER
                    : AiChatQueueRepository.DELIVERY_QUEUE;
            long queueId = queue.insert(row.parentSessionId(), row.userId(),
                    row.sourceIp() == null || row.sourceIp().isBlank() ? "subagent-report" : row.sourceIp(),
                    requestJson, Instant.now(), delivery);
            int updated = jdbc.update("UPDATE ai_chat_subagent_notification SET state='DELIVERED', queue_item_id=?, "
                    + "delivered_at=CURRENT_TIMESTAMP(6) WHERE notification_id=? AND state='PENDING'",
                    queueId, notificationId);
            if (updated != 1) {
                throw new IllegalStateException("Subagent notification state changed concurrently");
            }

            if (AiChatQueueRepository.DELIVERY_QUEUE.equals(delivery) && decision.canDispatch() && queueService != null) {
                String parentId = row.parentSessionId();
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            queueService.wakeNow(parentId);
                        }
                    });
                } else {
                    queueService.wakeNow(parentId);
                }
            }
            return true;
        });
        return Boolean.TRUE.equals(delivered);
    }

    /** Periodic & restart replay: delivers any PENDING outbox rows without ever re-running children. */
    @Scheduled(fixedDelayString = "${easyshell.chat.subagent-notification-interval-ms:3000}", initialDelay = 3000)
    public int replayPending() {
        int delivered = 0;
        try {
            List<String> pendingIds = jdbc.queryForList(
                    "SELECT notification_id FROM ai_chat_subagent_notification WHERE state='PENDING' "
                            + "ORDER BY created_at ASC LIMIT 50", String.class);
            for (String id : pendingIds) {
                try {
                    if (deliverPending(id)) delivered++;
                } catch (RuntimeException failure) {
                    log.warn("SUBAGENT_NOTIFICATION_REPLAY_FAILED notificationId={} exception={}",
                            id, failure.getClass().getSimpleName());
                }
            }
        } catch (DataAccessException unavailable) {
            if (!schemaWarningLogged) {
                schemaWarningLogged = true;
                log.warn("Subagent notification replay skipped: table unavailable");
            }
        }
        return delivered;
    }

    public Optional<Notification> findByChildRunId(String childRunId) {
        if (childRunId == null || childRunId.isBlank()) return Optional.empty();
        return jdbc.query("SELECT * FROM ai_chat_subagent_notification WHERE child_run_id=?",
                this::map, childRunId).stream().findFirst();
    }

    public List<Notification> listByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) return List.of();
        return jdbc.query("SELECT * FROM ai_chat_subagent_notification WHERE parent_session_id=? ORDER BY created_at ASC",
                this::map, parentSessionId);
    }

    static boolean isTerminal(String status) {
        return normalizeTerminalStatus(status) != null;
    }

    static String normalizeTerminalStatus(String status) {
        if (status == null) return null;
        String upper = status.trim().toUpperCase(java.util.Locale.ROOT);
        if ("SUCCESS".equals(upper)) return "COMPLETED";
        return TERMINAL_STATUSES.contains(upper) ? upper : null;
    }

    private AiChatRequest buildParentRequest(Notification row, AiChatSession parent) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(parent.getId());
        request.setMessage(renderSyntheticMessage(row));
        request.setSkipPlanning(true);
        var source = runs == null ? null : runs.deliverySource(parent.getId());
        var settings = source != null && queue.wasRunActor(parent.getId(), source.runId(), row.userId())
                ? source.settings() : null;
        // A queued completion is reference material, not a new request to act.
        request.setEnableTools(false);
        if (settings != null) {
            if (settings.provider() != null && !settings.provider().isBlank()) request.setProvider(settings.provider());
            if (settings.model() != null && !settings.model().isBlank()) request.setModel(settings.model());
            if (settings.targetAgentIds() != null) request.setTargetAgentIds(settings.targetAgentIds());
            if (settings.executionMode() != null && !settings.executionMode().isBlank()) {
                try {
                    request.setExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.valueOf(settings.executionMode()));
                } catch (IllegalArgumentException ignored) {
                    // Fall back to default execution mode when a legacy value is unknown.
                }
            }
            if (settings.agentKey() != null && !settings.agentKey().isBlank()) request.setAgentKey(settings.agentKey());
        } else if (Long.valueOf(row.userId()).equals(parent.getUserId())
                && parent.getProvider() != null && !parent.getProvider().isBlank()) {
            request.setProvider(parent.getProvider());
        }
        return request;
    }

    static String renderSyntheticMessage(Notification row) {
        String state = switch (row.terminalStatus()) {
            case "COMPLETED" -> "completed";
            case "FAILED" -> "failed";
            case "CANCELLED" -> "cancelled";
            default -> row.terminalStatus().toLowerCase(java.util.Locale.ROOT);
        };
        String safeDesc = sanitizeAttr(row.description());
        String safeAgent = sanitizeAttr(row.agentName());
        return "<background-result kind=\"subagent\""
                + " notificationId=\"" + sanitizeAttr(row.notificationId()) + "\""
                + " childSessionId=\"" + sanitizeAttr(row.childSessionId()) + "\""
                + " childRunId=\"" + sanitizeAttr(row.childRunId()) + "\""
                + " agent=\"" + safeAgent + "\""
                + " state=\"" + state + "\""
                + " description=\"" + safeDesc + "\">\n"
                + row.resultBody()
                + "\n</background-result>";
    }

    private String formatBody(String normalizedStatus, String rawContent) {
        String filtered = rawContent == null ? "" : filter.filter(rawContent).trim();
        if (filtered.isEmpty()) {
            filtered = switch (normalizedStatus) {
                case "FAILED" -> "Subagent failed before producing a response.";
                case "CANCELLED" -> "Subagent cancelled.";
                default -> NO_TEXT;
            };
        }
        return filtered.length() > MAX_RESULT_CHARS
                ? filtered.substring(0, MAX_RESULT_CHARS) + "\n...[truncated]"
                : filtered;
    }

    private static String sanitizeAttr(String value) {
        if (value == null) return "";
        return value.replace("\"", "'").replace("\n", " ").replace("\r", " ").trim();
    }

    private static String trim(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }

    private Notification map(ResultSet rs, int rowNum) throws SQLException {
        long rawQueueId = rs.getLong("queue_item_id");
        Long queueItemId = rs.wasNull() ? null : rawQueueId;
        return new Notification(
                rs.getString("notification_id"),
                rs.getString("parent_session_id"),
                rs.getString("child_session_id"),
                rs.getString("child_run_id"),
                rs.getLong("user_id"),
                rs.getString("source_ip"),
                rs.getString("agent_name"),
                rs.getString("description"),
                rs.getString("terminal_status"),
                rs.getString("result_body"),
                rs.getString("state"),
                queueItemId);
    }
}
