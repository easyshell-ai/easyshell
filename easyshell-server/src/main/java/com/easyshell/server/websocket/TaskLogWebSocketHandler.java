package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Slf4j
@Component
public class TaskLogWebSocketHandler extends TextWebSocketHandler {

    private final Map<String, CopyOnWriteArrayList<WebSocketSession>> taskSessions = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TaskRepository taskRepository;
    private final TaskTargetSnapshotRepository snapshotRepository;
    private final HostAclService hostAclService;
    private final UserRepository userRepository;
    private final JobRepository jobRepository;
    private final AuditLogService auditLogService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.UserSessionAccess userSessions;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.ai.security.SensitiveDataFilter sensitiveDataFilter;
    private final Map<WebSocketSession, TaskTargetSnapshot> bindings = new ConcurrentHashMap<>();
    private final Map<WebSocketSession, WebSocketSession> decoratedSessions = new ConcurrentHashMap<>();

    public TaskLogWebSocketHandler(TaskRepository taskRepository, TaskTargetSnapshotRepository snapshotRepository,
                                   HostAclService hostAclService, UserRepository userRepository,
                                   JobRepository jobRepository, AuditLogService auditLogService) {
        this.taskRepository = taskRepository;
        this.snapshotRepository = snapshotRepository;
        this.hostAclService = hostAclService;
        this.userRepository = userRepository;
        this.jobRepository = jobRepository;
        this.auditLogService = auditLogService;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        AgentWebSocketHandler.applyBlockingSendTimeout(session);
        Long userId = (Long) session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID);
        if (userId == null || !userSessions.isCurrent(session.getAttributes())) {
            log.warn("Task log WebSocket without authenticated user, closing");
            auditDenial(null, null);
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        String taskId = extractTaskId(session);
        if (taskId == null) {
            log.warn("Task log WebSocket with unusable task id, closing");
            auditDenial(userId, null);
            closeQuietly(session, CloseStatus.BAD_DATA);
            return;
        }

        // The handshake authenticates the connection. Check that the account is still active and the task exists.
        //  Reject missing tasks too. Fail closed without revealing whether a task ID exists.
        if (!canRead(userId, taskId, null)) {
            log.warn("Rejected task log WebSocket: user {} is not allowed to subscribe task {}",
                    userId, taskId);
            auditDenial(userId, taskId);
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }

        WebSocketSession decorated = new org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator(
                session, 5000, 512 * 1024);
        decoratedSessions.put(session, decorated);
        taskSessions.computeIfAbsent(taskId, k -> new CopyOnWriteArrayList<>()).add(decorated);
        log.debug("WebSocket connected for task: {}", taskId);
    }

    private boolean canRead(Long actor, String taskId, String jobId) {
        try {
            var user = actor == null ? null : userRepository.findById(actor).orElse(null);
            if (user == null || !Integer.valueOf(1).equals(user.getStatus()) || !taskRepository.existsById(taskId)) return false;
            if (jobId == null) return true;
            return jobRepository.existsByIdAndTaskId(jobId, taskId);
        } catch (RuntimeException unavailable) { return false; }
    }

    private void auditDenial(Long userId, String taskId) {
        try {
            auditLogService.logSync(userId, "SYSTEM", "WS_ACCESS_DENIED", "task", taskId,
                    "unauthorized task log subscription or send", null, "denied");
        } catch (Exception e) {
            log.error("Task log WebSocket denial audit failed; access remains denied");
        }
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            session.close(status);
        } catch (Exception ignored) {
            // best effort
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        bindings.remove(session);
        WebSocketSession decorated = decoratedSessions.remove(session);
        String taskId = extractTaskId(session);
        if (taskId != null) {
            var sessions = taskSessions.get(taskId);
            if (sessions != null) {
                sessions.remove(decorated == null ? session : decorated);
                if (sessions.isEmpty()) {
                    taskSessions.remove(taskId);
                }
            }
        }
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 10000)
    public void expireIdleSessions() {
        taskSessions.forEach((taskId, sessions) -> {
            for (var session : sessions) {
                Object actor = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID);
                if (!session.isOpen() || !userSessions.isCurrent(session.getAttributes())
                        || !canRead(actor instanceof Long id ? id : null, taskId, null)) {
                    closeSubscription(taskId, session);
                }
            }
        });
    }

    /** Close every live log subscription of an account whose sessions were revoked. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onUserSessionsRevoked(UserSessionsRevokedEvent event) {
        taskSessions.forEach((taskId, sessions) -> {
            for (var session : sessions) {
                if (event.userId().equals(session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID))) {
                    closeSubscription(taskId, session);
                }
            }
        });
    }

    public void sendLog(String taskId, String jobId, String logLine) {
        if (jobId == null) return;
        var sessions = taskSessions.get(taskId);
        if (sessions == null || sessions.isEmpty()) return;
        try {
            String payload = objectMapper.writeValueAsString(Map.of(
                    "taskId", taskId, "jobId", jobId, "log", sensitiveDataFilter.filter(logLine)));
            TextMessage message = new TextMessage(payload);
            for (WebSocketSession session : sessions) {
                if (!session.isOpen() || !sessionUnexpired(session)) {
                    closeSubscription(taskId, session);
                    continue;
                }
                try {
                    session.sendMessage(message);
                } catch (IOException e) {
                    log.warn("Failed to send log to session: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("Failed to serialize log message", e);
        }
    }

    /** Memory-only check: no database access on the log-hot path. */
    private static boolean sessionUnexpired(WebSocketSession session) {
        Object userId = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID);
        Object expiresAt = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_SESSION_EXPIRES_AT);
        return userId instanceof Long
                && expiresAt instanceof Instant instant
                && instant.isAfter(Instant.now());
    }

    private void closeSubscription(String taskId, WebSocketSession session) {
        var sessions = taskSessions.get(taskId);
        if (sessions != null) {
            sessions.remove(session);
            if (sessions.isEmpty()) {
                taskSessions.remove(taskId, sessions);
            }
        }
        decoratedSessions.entrySet().removeIf(entry -> entry.getValue() == session);
        closeQuietly(session, CloseStatus.POLICY_VIOLATION);
    }

    private String extractTaskId(WebSocketSession session) {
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
