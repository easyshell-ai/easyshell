package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import com.easyshell.server.workflow.engine.WorkflowEvent;
import com.easyshell.server.workflow.service.WorkflowRunProvenanceService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Live workflow run channel (design §6.4, {@code /ws/workflow/run/{runId}}).
 *
 * <p>The server forwards RUN_STARTED, NODE_STARTED, NODE_SUCCEEDED, NODE_FAILED,
 * NODE_SKIPPED, NODE_WAITING, NODE_CANCELLED, APPROVAL_REQUESTED, APPROVAL_DECIDED,
 * RUN_WAITING, RUN_SUCCEEDED, RUN_FAILED, RUN_CANCELLED, and RUN_TIMEOUT. The
 * client can send only PING, answered with PONG. Raw script-exec agent logs stay
 * on {@code /ws/task/log/{taskId}}; the monitor connects for each nodeRun.taskId.</p>
 *
 * <p>Lite authorization: the handshake authenticates, then
 * {@link #afterConnectionEstablished} requires an active account and an existing
 * run. It does not check the initiator, workflow creator, or roles. A missing run
 * or lookup failure is denied without disclosing existence. Close with
 * {@link CloseStatus#POLICY_VIOLATION} and audit at WARN, matching
 * {@link TaskLogWebSocketHandler} since the 1.1.2 fix.</p>
 */
@Slf4j
@Component
public class WorkflowRunWebSocketHandler extends TextWebSocketHandler {

    private final Map<String, CopyOnWriteArrayList<WebSocketSession>> runSessions = new ConcurrentHashMap<>();

    private final WorkflowRunRepository runRepository;
    private final UserRepository userRepository;
    private final WorkflowRepository workflowRepository;
    private final AuditLogService auditLogService;
    @Autowired
    private com.easyshell.server.security.LiteUserAccess liteUsers;
    private com.easyshell.server.security.UserSessionAccess userSessions;

    @Autowired
    public void setUserSessionAccess(com.easyshell.server.security.UserSessionAccess userSessions) {
        this.userSessions = userSessions;
    }
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    public WorkflowRunWebSocketHandler(WorkflowRunRepository runRepository,
                                       WorkflowRepository workflowRepository,
                                       AuditLogService auditLogService,
                                       UserRepository userRepository) {
        this.runRepository = runRepository;
        this.workflowRepository = workflowRepository;
        this.auditLogService = auditLogService;
        this.userRepository = userRepository;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        if (userSessions == null || !userSessions.isCurrent(session.getAttributes())) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        Object principal = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID);
        Long userId = principal instanceof Long id ? id : null;
        if (userId == null) {
            log.warn("Workflow run WebSocket without authenticated user, closing");
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        String runId = extractRunId(session);
        if (runId == null) {
            log.warn("Workflow run WebSocket with unusable run id, closing");
            closeQuietly(session, CloseStatus.BAD_DATA);
            return;
        }
        if (!canAccessRun(userId, runId)) {
            log.warn("Rejected workflow run WebSocket: user {} is not allowed to subscribe run {}",
                    userId, runId);
            auditDenial(userId, runId);
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        runSessions.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>()).add(session);
        log.debug("WebSocket connected for run: {}", runId);
    }

    /**
     * Authorize an active account if the run exists, without checking the initiator,
     * creator, or role. Fail closed on any error, including an unavailable repository.
     */
    private boolean canAccessRun(Long userId, String runId) {
        try {
            liteUsers.requireActive(userId);
            WorkflowRun run = runRepository.findById(runId).orElse(null);
            if (run == null) {
                return false;
            }
            return true;
        } catch (Exception e) {
            log.error("Run ownership check failed for run {}, denying subscription", runId, e);
            return false;
        }
    }

    /** Audit denial (§6.4, WARN and WS_ACCESS_DENIED). An audit write failure must not prevent closing the connection. */
    private void auditDenial(Long userId, String runId) {
        try {
            String name = userId == null ? "UNKNOWN" : userRepository.findById(userId)
                    .map(com.easyshell.server.model.entity.User::getUsername).orElse("UNKNOWN");
            auditLogService.logSync(userId, name, "WS_ACCESS_DENIED", "workflow_run", runId,
                    "unauthorized workflow run subscription", null, "denied");
        } catch (Exception e) {
            log.error("WS 越权审计写失败（仍关闭连接）: user={} run={} err={}", userId, runId, e.getMessage());
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        if (!reauthorize(session, extractRunId(session))) return;
        if ("PING".equalsIgnoreCase(message.getPayload())) {
            session.sendMessage(new TextMessage("PONG"));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String runId = extractRunId(session);
        if (runId != null) {
            var sessions = runSessions.get(runId);
            if (sessions != null) {
                sessions.remove(session);
                if (sessions.isEmpty()) {
                    runSessions.remove(runId);
                }
            }
        }
    }

    /** Send one workflow event. This is {@code WorkflowEventBroadcaster}'s sole entry point. */
    public void broadcast(WorkflowEvent event) {
        var sessions = runSessions.get(event.runId());
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        try {
            Map<String, Object> payload = Map.of(
                    "type", event.type(),
                    "runId", event.runId(),
                    "nodeKey", event.nodeKey() == null ? "" : event.nodeKey(),
                    "message", event.message() == null ? "" : event.message(),
                    "at", event.at().toString());
            TextMessage text = new TextMessage(objectMapper.writeValueAsString(payload));
            for (WebSocketSession session : sessions) {
                if (session.isOpen()) {
                    try {
                        if (!reauthorize(session, event.runId())) continue;
                        session.sendMessage(text);
                    } catch (IOException e) {
                        log.warn("Failed to push workflow event to session: {}", e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.error("Failed to serialize workflow event", e);
        }
    }

    private boolean reauthorize(WebSocketSession session, String runId) {
        Object principal = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID);
        Long userId = principal instanceof Long ? (Long) principal : null;
        if (userSessions != null && userSessions.isCurrent(session.getAttributes())
                && userId != null && runId != null && canAccessRun(userId, runId)) return true;
        log.warn("Revoked workflow run WebSocket: user {} run {}", userId, runId);
        auditDenial(userId, runId);
        var sessions = runId == null ? null : runSessions.get(runId);
        if (sessions != null) {
            sessions.remove(session);
            if (sessions.isEmpty()) runSessions.remove(runId, sessions);
        }
        closeQuietly(session, CloseStatus.POLICY_VIOLATION);
        return false;
    }

    /** Bound each idle pass; the cursor wraps so a busy first run cannot starve later sessions. */
    private int idleCursor;

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 10000)
    public synchronized void validateIdleSessions() {
        var snapshot = runSessions.values().stream().flatMap(List::stream).toList();
        if (snapshot.isEmpty()) { idleCursor = 0; return; }
        int count = Math.min(200, snapshot.size());
        for (int i = 0; i < count; i++) {
            WebSocketSession session = snapshot.get(Math.floorMod(idleCursor + i, snapshot.size()));
            reauthorize(session, extractRunId(session));
        }
        idleCursor = Math.floorMod(idleCursor + count, snapshot.size());
    }

    /** Close live run subscriptions when the account's sessions are revoked. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onUserSessionsRevoked(UserSessionsRevokedEvent event) {
        runSessions.forEach((runId, sessions) -> {
            for (var session : sessions) {
                if (event.userId().equals(session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID))) {
                    reauthorize(session, runId);
                }
            }
        });
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            session.close(status);
        } catch (Exception ignored) {
            // best effort
        }
    }

    private String extractRunId(WebSocketSession session) {
        // Path only: the URI also carries the handshake token in its query string.
        java.net.URI uri = session.getUri();
        if (uri == null || uri.getPath() == null) {
            return null;
        }
        String path = uri.getPath();
        String last = path.substring(path.lastIndexOf('/') + 1);
        return last.isBlank() ? null : last;
    }
}
