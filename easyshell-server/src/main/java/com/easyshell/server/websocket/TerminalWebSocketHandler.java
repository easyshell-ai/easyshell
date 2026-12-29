package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class TerminalWebSocketHandler extends TextWebSocketHandler {

    private final AgentWebSocketHandler agentHandler;
    private final HostAclService hostAclService;
    private final AuditLogService auditLogService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.UserSessionAccess userSessions;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final Map<String, Binding> bindings = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor revocationChecks = new ThreadPoolExecutor(
            2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), runnable -> {
                Thread thread = new Thread(runnable, "terminal-revocation-check");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    private record Binding(String sessionId, WebSocketSession browser, long userId, String agentId,
                           long generation, String connectionId, TerminalCommandAuditor auditor) { }

    public TerminalWebSocketHandler(AgentWebSocketHandler agentHandler,
                                    HostAclService hostAclService,
                                    AuditLogService auditLogService) {
        this.agentHandler = agentHandler;
        this.hostAclService = hostAclService;
        this.auditLogService = auditLogService;
        agentHandler.setTerminalHandler(this);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        AgentWebSocketHandler.applyBlockingSendTimeout(session);
        Object principal = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID);
        Long userId = principal instanceof Long id ? id : null;
        String agentId = extractAgentId(session);
        if (userId == null || !userSessions.isCurrent(session.getAttributes())) {
            denyAccess(session, null, agentId, "unauthenticated user");
            return;
        }

        if (agentId == null) {
            denyAccess(session, userId, null, "missing agent id");
            return;
        }

        OptionalLong generation;
        try {
            generation = hostAclService.activeGeneration(userId, agentId);
        } catch (Exception e) {
            log.warn("Terminal WebSocket authorization failed for user {}: {}",
                    userId, e.getClass().getSimpleName());
            denyAccess(session, userId, agentId, "authorization failed");
            return;
        }
        if (generation.isEmpty()) {
            denyAccess(session, userId, agentId, "terminal access denied");
            return;
        }

        String connectionId = agentHandler.terminalConnectionId(agentId, generation.getAsLong());
        if (connectionId == null) {
            session.sendMessage(new TextMessage("{\"type\":\"terminal_error\",\"data\":\"Agent not connected\"}"));
            session.close(CloseStatus.NORMAL);
            return;
        }

        String sessionId = "term_" + UUID.randomUUID().toString().replace("-", "");
        session.getAttributes().put("termSessionId", sessionId);

        String username = usernameOf(session);
        String ip = remoteIp(session);
        var auditor = new TerminalCommandAuditor(
                command -> auditLogService.log(userId, username, "TERMINAL_COMMAND", "agent", agentId,
                        "session=" + sessionId + "; command=" + command, ip, "success"));
        var binding = new Binding(sessionId, session, userId, agentId, generation.getAsLong(), connectionId, auditor);
        bindings.put(sessionId, binding);
        if (!session.isOpen()) {
            detach(binding);
            return;
        }
        if (!revalidate(binding)) return;

        if (!send(binding, Map.of("type", "terminal_open", "sessionId", sessionId))) {
            if (detach(binding)) {
                try {
                    session.sendMessage(new TextMessage("{\"type\":\"terminal_error\",\"data\":\"Failed to open terminal on agent\"}"));
                    session.close(CloseStatus.NORMAL);
                } finally {
                    // A timed-out send can already have opened the PTY.
                    releasePty(binding);
                }
            }
            return;
        }

        // Wait for agent to confirm PTY is ready before notifying the browser
        log.info("Terminal session opened: {} for agent: {}, waiting for agent ready", sessionId, agentId);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        Binding binding = browserBinding(session);
        if (binding == null || !revalidate(binding)) return;
        String sessionId = binding.sessionId();

        var node = objectMapper.readTree(message.getPayload());
        String type = node.has("type") ? node.get("type").asText() : "";

        Map<String, Object> forwardMsg;
        String input = null;
        switch (type) {
            case "input" -> {
                input = node.path("data").asText("");
                forwardMsg = Map.of(
                        "type", "terminal_input",
                        "sessionId", sessionId,
                        "data", input
                );
            }
            case "resize" -> {
                int cols = node.has("cols") ? node.get("cols").asInt() : 80;
                int rows = node.has("rows") ? node.get("rows").asInt() : 24;
                forwardMsg = Map.of(
                        "type", "terminal_resize",
                        "sessionId", sessionId,
                        "cols", cols,
                        "rows", rows
                );
            }
            default -> {
                return;
            }
        }

        if (!send(binding, forwardMsg)) {
            if (endSession(binding)) releasePty(binding);
        } else if (input != null) {
            binding.auditor().accept(input);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String sessionId = (String) session.getAttributes().get("termSessionId");
        if (sessionId == null) return;

        Binding binding = browserBinding(session);
        boolean detached = binding != null && detach(binding);
        // A browser write from legacy ingress can synchronously invoke its close callback.
        agentHandler.afterTerminalConnectionFenceRelease(() -> {
            if (detached) {
                if (!authorized(binding)) {
                    denyAccess(session, binding.userId(), binding.agentId(), "terminal authorization lost");
                }
                releasePty(binding);
            }
            auditLifecycle(session, "TERMINAL_CLOSE", extractAgentId(session), "success");
            log.info("Terminal session closed: {}", sessionId);
        });
    }

    public void handleAgentReady(String sessionId) {
        Binding binding = bindings.get(sessionId);
        if (binding == null || !binding.browser().isOpen() || !revalidate(binding)) return;
        WebSocketSession session = binding.browser();

        try {
            if (!sendToBrowser(binding, Map.of("type", "terminal_ready", "sessionId", sessionId))) return;
            auditLifecycle(session, "TERMINAL_OPEN", binding.agentId(), "success");
            log.info("Terminal ready forwarded to browser: {}", sessionId);
        } catch (IOException e) {
            log.warn("Failed to send terminal_ready to browser: {}", e.getMessage());
        }
    }

    private void auditLifecycle(WebSocketSession session, String action, String agentId, String result) {
        Object actor=session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USER_ID);
        Object name=session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USERNAME);
        auditLogService.logSync(actor instanceof Long id ? id : null, name instanceof String text ? text : "unknown",
                action,"agent",agentId,null,null,result);
    }

    public void handleAgentOutput(String sessionId, String data) {
        Binding binding = bindings.get(sessionId);
        if (binding == null || !binding.browser().isOpen() || !revalidate(binding)) return;
        binding.auditor().observeOutput(data);

        try {
            sendToBrowser(binding, Map.of("type", "output", "data", data));
        } catch (IOException e) {
            log.warn("Failed to send terminal output to browser: {}", e.getMessage());
        }
    }

    public void handleAgentError(String sessionId, String error) {
        Binding binding = bindings.get(sessionId);
        if (binding == null || !binding.browser().isOpen() || !revalidate(binding)) return;

        try {
            sendToBrowser(binding, Map.of("type", "error", "data", error));
        } catch (IOException e) {
            log.warn("Failed to send terminal error to browser: {}", e.getMessage());
        }
    }

    /** Only the Agent connection that opened the PTY may send its output. */
    boolean isSessionOwnedByAgent(String sessionId, String agentId, long generation, String connectionId) {
        Binding binding = sessionId == null ? null : bindings.get(sessionId);
        return binding != null && binding.generation() == generation && binding.agentId().equals(agentId)
                && binding.connectionId().equals(connectionId);
    }

    private Binding browserBinding(WebSocketSession browser) {
        var id = browser.getAttributes().get("termSessionId");
        Binding binding = id instanceof String sessionId ? bindings.get(sessionId) : null;
        return binding != null && binding.browser() == browser ? binding : null;
    }

    private boolean attached(Binding binding) {
        return bindings.get(binding.sessionId()) == binding;
    }

    private boolean detach(Binding binding) {
        return bindings.remove(binding.sessionId(), binding);
    }

    void agentDisconnected(String agentId, long generation, String connectionId) {
        for (var binding : bindings.values()) {
            if (binding.generation() == generation && binding.agentId().equals(agentId)
                    && binding.connectionId().equals(connectionId)) endSession(binding);
        }
    }

    private boolean endSession(Binding binding) {
        if (!detach(binding)) return false;
        try {
            binding.browser().close(CloseStatus.GOING_AWAY);
        } catch (Exception failure) {
            log.warn("Failed to close detached terminal {}", binding.sessionId(), failure);
        }
        return true;
    }

    private boolean send(Binding binding, Map<String, Object> message) throws IOException {
        return agentHandler.sendTerminalFrame(binding.agentId(), binding.generation(), binding.connectionId(),
                objectMapper.writeValueAsString(message), () -> attached(binding));
    }

    private boolean sendToBrowser(Binding binding, Map<String, Object> message) throws IOException {
        var response = new TextMessage(objectMapper.writeValueAsString(message));
        if (!attached(binding)) return false;
        binding.browser().sendMessage(response);
        return true;
    }

    private void releasePty(Binding binding) {
        try {
            agentHandler.sendTerminalFrame(binding.agentId(), binding.generation(), binding.connectionId(),
                    objectMapper.writeValueAsString(Map.of("type", "terminal_close", "sessionId", binding.sessionId())),
                    () -> true);
        } catch (Exception unavailable) {
            log.warn("Unable to release terminal {}", binding.sessionId());
        }
    }

    private static String usernameOf(WebSocketSession session) {
        Object name = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USERNAME);
        return name instanceof String text && !text.isBlank() ? text : "unknown";
    }

    private static String remoteIp(WebSocketSession session) {
        var address = session.getRemoteAddress();
        return address == null ? null : address.getHostString();
    }

    @Scheduled(fixedDelay = 10000)
    public void expireIdleSessions() {
        for (Binding binding : bindings.values()) {
            if (revalidate(binding) && !binding.connectionId().equals(
                    agentHandler.terminalConnectionId(binding.agentId(), binding.generation()))) {
                endSession(binding);
            }
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onUserSessionsRevoked(UserSessionsRevokedEvent event) {
        try {
            revocationChecks.execute(() -> {
                for (Binding binding : bindings.values()) {
                    // The event identifies the user, not a particular login. Re-read committed
                    // authorization so a fresh session for the same user stays connected.
                    if (event.userId().equals(binding.userId())) revalidate(binding);
                }
            });
        } catch (RejectedExecutionException unavailable) {
            // Frame authorization and the idle sweep still fail closed. Never run work on the
            // publishing thread: the committed transaction's connection may still be checked out.
            log.debug("Terminal revocation check deferred to the idle sweep");
        }
    }

    @PreDestroy
    public void stopRevocationChecks() {
        revocationChecks.shutdownNow();
    }

    private boolean authorized(Binding binding) {
        try {
            return userSessions.isCurrent(binding.browser().getAttributes())
                    && hostAclService.isActiveGeneration(binding.userId(), binding.agentId(), binding.generation());
        } catch (Exception e) {
            log.warn("Terminal WebSocket authorization recheck failed: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    private boolean revalidate(Binding binding) {
        if (!attached(binding)) return false;
        if (authorized(binding)) return attached(binding);
        if (detach(binding)) {
            // Legacy ingress still owns the identity row. A cleanup send needs the same
            // fence on the writer thread, so neither socket I/O nor audit can run here.
            agentHandler.afterTerminalConnectionFenceRelease(() -> {
                denyAccess(binding.browser(), binding.userId(), binding.agentId(), "terminal authorization lost");
                releasePty(binding);
            });
        }
        return false;
    }

    /** Close and audit independently. A failure in either must not register or open the terminal. */
    private void denyAccess(WebSocketSession session, Long userId, String agentId, String reason) {
        // audit_log.resource_id and agent.id are limited to 64 characters. An overlong invalid path must not prevent auditing.
        String auditAgentId = agentId != null && agentId.length() <= 64 ? agentId : null;
        String logAgentId = auditAgentId == null ? "<invalid>"
                : auditAgentId.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]", "?");
        log.warn("Rejected terminal WebSocket: user={} agent={} reason={}", userId, logAgentId, reason);
        try {
            session.close(CloseStatus.POLICY_VIOLATION);
        } catch (Exception e) {
            log.warn("Failed to close rejected terminal WebSocket: {}", e.getClass().getSimpleName());
        }
        try {
            Object username = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_USERNAME);
            String auditUsername = username instanceof String name && !name.isBlank() ? name : "SYSTEM";
            auditLogService.logSync(userId, auditUsername, "WS_ACCESS_DENIED", "agent", auditAgentId,
                    reason, null, "denied");
        } catch (Exception e) {
            log.error("Failed to audit rejected terminal WebSocket for user {}: {}",
                    userId, e.getClass().getSimpleName());
        }
    }

    private String extractAgentId(WebSocketSession session) {
        // The session URI includes the query string (the handshake token), so only the path
        // part may be used - otherwise "?token=..." ends up glued to the agent id.
        String path = pathOf(session.getUri());
        if (path == null) {
            return null;
        }
        String last = path.substring(path.lastIndexOf('/') + 1);
        if (last.isBlank()) {
            return null;
        }
        try {
            return java.net.URLDecoder.decode(last, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return last;
        }
    }

    private static String pathOf(java.net.URI uri) {
        if (uri == null) {
            return null;
        }
        try {
            return URI.create(uri.toString()).getPath();
        } catch (Exception e) {
            return uri.getPath();
        }
    }
}
