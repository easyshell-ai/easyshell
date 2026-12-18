package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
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
import java.util.Objects;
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
 *   <li>When a root parent is actively running with an {@code OPEN} steer gate, the synthetic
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
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;
    private final TransactionTemplate recording;
    private final TransactionTemplate admission;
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
            SensitiveDataFilter filter,
            ObjectMapper json,
            PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.queue = queue;
        this.gate = gate;
        this.filter = filter;
        this.json = json;
        this.recording = new TransactionTemplate(transactions);
        this.admission = new TransactionTemplate(transactions);
        this.admission.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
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

    /** Resolve the direct parent and record the resumed outcome in the caller's transaction. */
    String recordForChildSession(String childSessionId, String childRunId,
                                 String status, String content, Long userId, String sourceIp) {
        if (!isTerminal(status)) return null;
        return recording.execute(tx -> {
            var child = sessions.findById(childSessionId).orElseThrow();
            if (child.getParentSessionId() == null) return null;
            if (userId == null || !userId.equals(child.getUserId()) || !childSessionId.equals(child.getId())) {
                throw new IllegalStateException("Subagent outcome actor or session mismatch");
            }
            return record(child.getParentSessionId(), childSessionId, childRunId, userId, sourceIp,
                    child.getAgentName(), child.getTitle() == null || child.getTitle().isBlank()
                            ? "subagent task" : child.getTitle(), status, content);
        });
    }

    public String recordAndDeliverForChildSession(String childSessionId, String childRunId,
                                                  String status, String content, Long userId, String sourceIp) {
        String id = recordForChildSession(childSessionId, childRunId, status, content, userId, sourceIp);
        deliverPending(id);
        return id;
    }

    /** Idempotently records one terminal report for {@code childRunId} and delivers it to parent inbox. */
    public String recordAndDeliver(String parentSessionId, String childSessionId, String childRunId,
                                   long userId, String sourceIp, String agentName, String description,
                                   String status, String content) {
        String notificationId = record(parentSessionId, childSessionId, childRunId, userId, sourceIp,
                agentName, description, status, content);
        deliverPending(notificationId);
        return notificationId;
    }

    /** Persists at most one outbox row per {@code childRunId}. Returns the stable {@code notificationId}. */
    public String record(String parentSessionId, String childSessionId, String childRunId,
                         long userId, String sourceIp, String agentName, String description,
                         String status, String content) {
        String normalizedStatus = normalizeTerminalStatus(status);
        if (normalizedStatus == null) return null;
        if (parentSessionId == null || parentSessionId.isBlank() || childSessionId == null || childSessionId.isBlank()
                || parentSessionId.equals(childSessionId) || childRunId == null || childRunId.isBlank() || userId <= 0) {
            throw new IllegalArgumentException("Invalid subagent outcome identity");
        }
        String ip = trim(sourceIp, 64);
        String safeAgent = trim(filter.filter(agentName == null || agentName.isBlank() ? "subagent" : agentName), 64);
        String safeDesc = trim(filter.filter(description == null || description.isBlank() ? safeAgent : description), 255);
        String body = formatBody(normalizedStatus, content);
        String candidateId = "subnotif_" + UUID.randomUUID().toString().replace("-", "");

        return recording.execute(tx -> {
            try {
                int inserted = jdbc.update("INSERT INTO ai_chat_subagent_notification "
                                + "(notification_id, parent_session_id, child_session_id, child_run_id, user_id, "
                                + "source_ip, agent_name, description, terminal_status, result_body, state) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,'PENDING')",
                        candidateId, parentSessionId, childSessionId, childRunId, userId,
                        ip, safeAgent, safeDesc, normalizedStatus, body);
                if (inserted != 1) throw new IllegalStateException("Subagent outcome was not recorded");
                return candidateId;
            } catch (DuplicateKeyException duplicate) {
                // A locking read sees the winning insert even under MySQL repeatable read.
                var existing = jdbc.query("SELECT * FROM ai_chat_subagent_notification WHERE child_run_id=? FOR UPDATE",
                        this::map, childRunId).stream().findFirst().orElseThrow(() -> duplicate);
                var expected = new Notification(existing.notificationId(), parentSessionId, childSessionId,
                        childRunId, userId, ip, safeAgent, safeDesc, normalizedStatus, body,
                        existing.state(), existing.queueItemId());
                if (!existing.equals(expected)) throw new IllegalStateException("Conflicting subagent outcome", duplicate);
                return existing.notificationId();
            }
        });
    }

    /**
     * Atomically admits a PENDING notification into the parent session inbox once.
     * Returns true if delivered in this call; false if already delivered, discarded, or deferred.
     */
    public boolean deliverPending(String notificationId) {
        if (notificationId == null || notificationId.isBlank()) return false;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            afterCommit(() -> {
                try {
                    admit(notificationId);
                } catch (RuntimeException deferred) {
                    log.warn("SUBAGENT_NOTIFICATION_DEFERRED notificationId={} exception={}",
                            notificationId, deferred.getClass().getSimpleName());
                }
            });
            return false;
        }
        return admit(notificationId);
    }

    private boolean admit(String notificationId) {
        Boolean delivered = admission.execute(tx -> {
            List<Notification> rows = jdbc.query(
                    "SELECT * FROM ai_chat_subagent_notification WHERE notification_id=? FOR UPDATE",
                    this::map, notificationId);
            if (rows.isEmpty()) return false;
            Notification row = rows.get(0);
            if (!"PENDING".equals(row.state()) || row.queueItemId() != null) return false;

            // Only a proven identity or permission failure is permanent. Storage errors roll back to PENDING.
            if (!activeTarget(row)) return discard(notificationId);
            var decision = gate.evaluateLocked(row.parentSessionId());
            var parent = decision.session();
            if (!directChild(row, parent)) return discard(notificationId);

            AiChatRequest request = parentRequest(row);
            String requestJson;
            try {
                requestJson = json.writeValueAsString(request);
            } catch (Exception invalid) {
                log.warn("SUBAGENT_NOTIFICATION_ENCODE_FAILED notificationId={} exception={}",
                        notificationId, invalid.getClass().getSimpleName());
                return false;
            }

            String delivery = parent.parentId() == null && decision.canSteer()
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
                afterCommit(() -> queueService.wakeNow(row.parentSessionId()));
            }
            return true;
        });
        return Boolean.TRUE.equals(delivered);
    }

    private static void afterCommit(Runnable work) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { work.run(); }
        });
    }

    private boolean activeTarget(Notification row) {
        // A shared root's creator need not be the actor that delegated the child.
        return row.userId() > 0 && !row.childSessionId().equals(row.parentSessionId()) && jdbc.queryForList("""
                SELECT p.id FROM ai_chat_session p
                WHERE p.id=? AND p.archived_at IS NULL AND (p.parent_session_id IS NULL OR p.user_id=?)
                    AND EXISTS (SELECT 1 FROM sys_user WHERE id=? AND status=1)
                FOR UPDATE
                """, String.class, row.parentSessionId(), row.userId(), row.userId()).equals(List.of(row.parentSessionId()));
    }

    private boolean directChild(Notification row, AiChatQueueRepository.DeliverySession parent) {
        if (parent.archived() || !row.parentSessionId().equals(parent.id())) return false;
        var child = queue.lockSession(row.childSessionId()).orElse(null);
        if (child == null || child.archived() || !row.childSessionId().equals(child.id())
                || !parent.id().equals(child.parentId()) || row.userId() != child.owner()
                || !Objects.equals(parent.workspaceClusterId(), child.workspaceClusterId())) return false;
        if (Objects.equals(parent.resourceAgentId(), child.resourceAgentId())) return true;
        // Only a workspace root may delegate with a cluster binding it does not itself carry.
        return parent.parentId() == null && parent.resourceAgentId() == null
                && parent.workspaceClusterId() != null && !jdbc.queryForList("""
                SELECT id FROM resource_ai_agent WHERE id=? AND resource_type='CLUSTER' AND resource_id=?
                """, String.class, child.resourceAgentId(), parent.workspaceClusterId().toString()).isEmpty();
    }

    private boolean discard(String notificationId) {
        jdbc.update("UPDATE ai_chat_subagent_notification SET state='DISCARDED', delivered_at=CURRENT_TIMESTAMP(6) "
                + "WHERE notification_id=? AND state='PENDING'", notificationId);
        return false;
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

    static AiChatRequest parentRequest(Notification row) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(row.parentSessionId());
        request.setMessage(renderSyntheticMessage(row));
        request.setEnableTools(false);
        return request;
    }

    static String renderSyntheticMessage(Notification row) {
        return SubagentReportReference.from(row).render(row.resultBody());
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
