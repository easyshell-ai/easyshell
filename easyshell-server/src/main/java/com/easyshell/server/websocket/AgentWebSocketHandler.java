package com.easyshell.server.websocket;

import com.easyshell.server.ai.ops.OpsAdmissionBusy;
import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.service.TaskTrafficBudget;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.HostActionService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import com.easyshell.server.service.FileProxyService;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

@Slf4j
@Component
@RequiredArgsConstructor
public class AgentWebSocketHandler extends TextWebSocketHandler {

    private final TaskService taskService;
    private final JobRepository jobRepository;
    private final JdbcTemplate jdbc;
    private AgentConnectionFence connectionFence;
    private JobSendLedger sendLedger;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TaskTrafficBudget taskTrafficBudget;

    @org.springframework.beans.factory.annotation.Autowired
    public void setSendProtocol(AgentConnectionFence connectionFence, JobSendLedger sendLedger) {
        this.connectionFence = connectionFence;
        this.sendLedger = sendLedger;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMetrics(io.micrometer.core.instrument.MeterRegistry registry) {
        io.micrometer.core.instrument.Gauge.builder("easyshell.agent.socket.writers.active", socketWriters,
                java.util.concurrent.ThreadPoolExecutor::getActiveCount).register(registry);
        io.micrometer.core.instrument.Gauge.builder("easyshell.agent.socket.writers.queued", socketWriters,
                pool -> pool.getQueue().size()).register(registry);
        rejectedDispatches = registry.counter("easyshell.agent.socket.writers.rejected");
    }
    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Map<String, WebSocketSession> agentSessions = new ConcurrentHashMap<>();
    private final Map<WebSocketSession, Connection> connections = new ConcurrentHashMap<>();
    private record Connection(String id, long generation, WebSocketAuthInterceptor.AgentAuthKind kind, Instant expiry) {}
    public enum DispatchOutcome { SENT, NOT_SENT, UNKNOWN }
    /**
     * Why a dispatch was not sent. NOT_SENT alone is not diagnosable: it may mean the host is
     * offline, the identity changed, or the connection mode cannot satisfy a bound operation.
     */
    public enum DispatchFailure {
        NONE,
        NOT_CONNECTED,
        LEGACY_BOUND_UNSUPPORTED,
        GENERATION_CHANGED,
        IDENTITY_INACTIVE,
        SESSION_INVALID,
        QUEUE_SATURATED,
        DUPLICATE_ATTEMPT,
        CLAIM_REJECTED,
        OPS_ADMISSION_BUSY,
        SEND_FAILED,
        SEND_TIMEOUT,
        FENCE_FAILED,
        DEADLINE_EXPIRED
    }
    /** Outcome plus non-secret diagnostics safe to show to the user/AI. */
    public record DispatchResult(DispatchOutcome outcome, DispatchFailure failure,
                                 Long expectedGeneration, Long currentGeneration, String authMode) {
        public static DispatchResult sent() {
            return new DispatchResult(DispatchOutcome.SENT, DispatchFailure.NONE, null, null, null);
        }
        public static DispatchResult notSent(DispatchFailure failure, Long expectedGeneration,
                                             Long currentGeneration, String authMode) {
            return new DispatchResult(DispatchOutcome.NOT_SENT, failure, expectedGeneration,
                    currentGeneration, authMode);
        }
        public static DispatchResult unknown(DispatchFailure failure, Long expectedGeneration,
                                             Long currentGeneration, String authMode) {
            return new DispatchResult(DispatchOutcome.UNKNOWN, failure, expectedGeneration,
                    currentGeneration, authMode);
        }
        public static DispatchResult unknown(DispatchFailure failure) {
            return unknown(failure, null, null, null);
        }
    }
    /** Host actions are at-most-once: only NOT_SENT proves that no frame was written. */
    public enum HostActionSendOutcome { SENT, NOT_SENT, UNKNOWN }
    private TerminalWebSocketHandler terminalHandler;
    private FileProxyService fileProxyService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private HostActionService hostActionService;
    // The worker owns the WHOLE fence until the actual blocking write exits. Caller timeout
    // is not cancellation or proof of transport termination. A bounded queue absorbs bursts
    // without turning every saturation into UNKNOWN.
    private final java.util.concurrent.ThreadPoolExecutor socketWriters = new java.util.concurrent.ThreadPoolExecutor(
            4, 16, 30, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(256),
            runnable -> { Thread thread = new Thread(runnable, "agent-socket-writer"); thread.setDaemon(true); return thread; },
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private io.micrometer.core.instrument.Counter rejectedDispatches;
    private static final long SEND_TIMEOUT_SECONDS = 5;
    static final long BLOCKING_SEND_TIMEOUT_MILLIS = 4000;
    static final String BLOCKING_SEND_TIMEOUT_PROPERTY = "org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT";

    private static final class SendDeadline {
        private final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(SEND_TIMEOUT_SECONDS);
        private boolean expired;
        synchronized void expire() { expired = true; }
        synchronized boolean open() { return !expired && System.nanoTime() < deadline; }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String agentId = extractAgentId(session);
        if (agentId == null) {
            try {
                session.close(CloseStatus.BAD_DATA);
            } catch (Exception ignored) {
                // best effort
            }
            return;
        }

        try {
            configureBlockingSendTimeout(session);
            connectionFence.withIdentity(agentId, identity -> {
                Object generation = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_GENERATION);
                Object expiry = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_EXPIRES_AT);
                Object kind = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND);
                if (!(generation instanceof Long value) || value != identity.generation() || !identity.active()
                        || !(expiry instanceof Instant expires) || !expires.isAfter(Instant.now())
                        || !(kind instanceof WebSocketAuthInterceptor.AgentAuthKind authKind)) {
                    closeRejected(session);
                    return null;
                }
                connections.put(session, new Connection(java.util.UUID.randomUUID().toString(), value, authKind, expires));
                registerConnection(session, agentId);
                return null;
            });
        } catch (Exception failure) {
            log.warn("Agent {} connection rejected: {}", agentId, failure.getClass().getSimpleName());
            closeRejected(session);
            return;
        }
        // A restart/reboot acknowledgement can be lost when the Agent exits. Reconnection with
        // the same generation is the durable success signal. Keep this outside the connection
        // fence so an audit/database hiccup can never reject an otherwise valid Agent.
        HostActionService actions = hostActionService;
        Object generation = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_GENERATION);
        if (actions != null && generation instanceof Long value && session.isOpen()
                && agentSessions.get(agentId) == session) {
            try {
                actions.agentReconnected(agentId, value);
            } catch (RuntimeException reconciliationFailure) {
                log.warn("Agent {} reconnect reconciliation deferred: {}", agentId,
                        reconciliationFailure.getClass().getSimpleName());
            }
        }
    }

    private void registerConnection(WebSocketSession session, String agentId) {
        WebSocketSession previous = agentSessions.get(agentId);
        Connection previousConnection = previous == null ? null : connections.get(previous);
        Connection incoming = connections.get(session);
        if (previous != null && previousConnection != null
                && (previousConnection.generation() != incoming.generation() || !previous.isOpen())) {
            // Identity lock makes installation replacement atomic with sending and retirement.
            agentSessions.remove(agentId, previous);
            connections.remove(previous);
            reconcileAfterDisconnect(agentId, previousConnection);
            closeRejected(previous);
        }
        WebSocketSession owner = agentSessions.compute(agentId,
                (id, existing) -> existing == null || !existing.isOpen() ? session : existing);
        if (owner != session) {
            connections.remove(session);
            // Another live connection already owns this agentId. Reject the newcomer instead of
            // silently hijacking the mapping (which used to evict the real agent permanently).
            log.warn("Rejecting duplicate agent connection for {} (session {})", agentId, session.getId());
            closeRejected(session);
            return;
        }
        log.info("Agent WebSocket connected: {}", agentId);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        if (connectionFence != null && connectionFence.heldByCurrentThread()) {
            // Tomcat may synchronously invoke onClose from a failed blocking send. Defer the
            // callback itself, not just close(), until the owning transaction releases identity.
            connectionFence.afterRelease(() -> afterConnectionClosed(session, status));
            return;
        }
        String agentId = extractAgentId(session);
        if (agentId == null) {
            return;
        }
        // Only drop the mapping if this session is still the registered one, otherwise a
        // reconnecting agent would be evicted by the closing of its predecessor.
        try {
            connectionFence.withIdentity(agentId, identity -> {
                Connection connection = connections.remove(session);
                agentSessions.remove(agentId, session);
                reconcileAfterDisconnect(agentId, connection);
                return null;
            });
        } catch (Exception failure) {
            // Durable lease recovery handles DB outages; never fail another connection's jobs.
            agentSessions.remove(agentId, session);
            connections.remove(session);
            log.warn("Deferred disconnected send reconciliation for {}", agentId, failure);
        }
        log.info("Agent WebSocket disconnected: {} (status={})", agentId, status);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        String agentId = extractAgentId(session);
        if (agentId == null) return;
        try {
            JsonNode node = objectMapper.readTree(message.getPayload());
            String type = node.path("type").asText("");
            Connection connection = connections.get(session);
            // Data-plane frames for a bound connection do not change identity or job state.
            // They still require a live in-memory connection; log/result keep the DB fence.
            if (connection != null && connection.kind() == WebSocketAuthInterceptor.AgentAuthKind.BOUND
                    && isDataPlaneType(type)) {
                if (validSessionInMemory(session, agentId)) processMessage(session, message, node, type, agentId);
                else closeRejected(session);
                return;
            }
            Function<HostIdentityService.Identity, Void> action = identity -> {
                if (validSessionLocked(session, agentId, identity)) {
                    processMessage(session, message, node, type, agentId);
                }
                return null;
            };
            boolean receipt = "result".equals(type) || "log".equals(type);
            Supplier<Void> fenced = () -> receipt
                    ? connectionFence.withReceiptIdentity(agentId, action)
                    : connectionFence.withIdentity(agentId, action);
            // Admission stays synchronous, in this connection's receive order, before any DB lock.
            if (taskTrafficBudget != null && "result".equals(type)) taskTrafficBudget.result(fenced);
            else if (taskTrafficBudget != null && "log".equals(type)) taskTrafficBudget.log(fenced);
            else fenced.get();
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException dbFailure) {
            // Transient DB hiccups must not sever an authenticated Agent WebSocket mid-task.
            log.warn("Transient database error handling message for agent {}: {}",
                    agentId, dbFailure.getClass().getSimpleName());
        } catch (Exception failure) {
            log.warn("Agent {} message rejected: {}", agentId, failure.getClass().getSimpleName());
            closeRejected(session);
        }
    }

    private static boolean isDataPlaneType(String type) {
        return type.startsWith("terminal_") || type.startsWith("file_");
    }

    private boolean validSessionInMemory(WebSocketSession session, String agentId) {
        Connection connection = connections.get(session);
        if (connection == null || !session.isOpen() || agentSessions.get(agentId) != session
                || !connection.expiry().isAfter(Instant.now())) return false;
        Object authenticatedId = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_ID);
        Object kind = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND);
        if (!agentId.equals(authenticatedId) || kind != connection.kind()) return false;
        if (connection.kind() == WebSocketAuthInterceptor.AgentAuthKind.BOUND) {
            Object attribute = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_BOUND_AGENT);
            return attribute instanceof WebSocketAuthInterceptor.BoundAgent bound
                    && bound.agentId().equals(agentId) && bound.generation() == connection.generation()
                    && bound.expiresAt() != null && bound.expiresAt().equals(connection.expiry());
        }
        return false;
    }

    private void processMessage(WebSocketSession session, TextMessage message, JsonNode node, String type, String agentId) {
        try {
            log.debug("Agent message received: agent={}, type={}, payload_length={}", agentId, type, message.getPayloadLength());

            switch (type) {
                case "log" -> {
                    String jobId = node.get("jobId").asText();
                    String logLine = node.get("log").asText();
                    log.debug("Agent {} log received for job {}", agentId, jobId);
                    Connection connection = connections.get(session);
                    if (connection != null && sendLedger.owns(jobId, agentId, connection.generation(), connection.id())) {
                        taskService.appendJobLog(jobId, sendLedger.safeOutput(logLine), agentId);
                    }
                }
                case "result" -> {
                    String jobId = node.get("jobId").asText();
                    Integer status = JobResultRequest.readReportedInteger(node.get("status"));
                    log.info("Agent {} result for job {}: status={}", agentId, jobId, status);
                    JobResultRequest result = JobResultRequest.builder()
                            .jobId(jobId)
                            .status(status)
                            .exitCode(JobResultRequest.readReportedInteger(node.get("exitCode")))
                            .output(node.path("output").textValue())
                            .outputCoverage(node.path("outputCoverage").textValue())
                            .resultPayload(node.path("resultPayload").textValue())
                            .build();
                    Connection connection = connections.get(session);
                    if (connection != null) sendLedger.result(result, agentId, connection.generation(), connection.id());
                }
                case "terminal_output" -> {
                    String sessionId = node.has("sessionId") ? node.get("sessionId").asText() : "";
                    String data = node.has("data") ? node.get("data").asText() : "";
                    if (ownsTerminal(session, agentId, sessionId)) {
                        terminalHandler.handleAgentOutput(sessionId, data);
                    } else {
                        log.warn("Ignoring terminal_output for session {} not owned by agent {}", sessionId, agentId);
                    }
                }
                case "terminal_ready" -> {
                    String sessionId = node.has("sessionId") ? node.get("sessionId").asText() : "";
                    if (ownsTerminal(session, agentId, sessionId)) {
                        terminalHandler.handleAgentReady(sessionId);
                    } else {
                        log.warn("Ignoring terminal_ready for session {} not owned by agent {}", sessionId, agentId);
                    }
                }
                case "terminal_error" -> {
                    String sessionId = node.has("sessionId") ? node.get("sessionId").asText() : "";
                    String data = node.has("data") ? node.get("data").asText() : "";
                    if (ownsTerminal(session, agentId, sessionId)) {
                        terminalHandler.handleAgentError(sessionId, data);
                    } else {
                        log.warn("Ignoring terminal_error for session {} not owned by agent {}", sessionId, agentId);
                    }
                }
                case "file_list_result", "file_download_chunk", "file_result" -> {
                    String requestId = node.has("requestId") ? node.get("requestId").asText() : "";
                    Object authenticatedAgent = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_ID);
                    if (fileProxyService != null && !requestId.isEmpty()
                            && authenticatedAgent instanceof String fileAgentId && !fileAgentId.isBlank()) {
                        fileProxyService.handleFileResponse(fileAgentId, requestId, message.getPayload());
                    }
                }
                case "host_action_result" -> {
                    String actionId = node.has("actionId") && node.get("actionId").isTextual()
                            ? node.get("actionId").asText() : "";
                    String status = node.has("status") && node.get("status").isTextual()
                            ? node.get("status").asText() : "";
                    String detail = node.has("detail") && node.get("detail").isTextual()
                            ? node.get("detail").asText() : null;
                    Connection connection = connections.get(session);
                    HostActionService actions = hostActionService;
                    if (actions != null && connection != null) {
                        // The generation check rejects a result from a replaced/retired identity.
                        actions.applyResult(agentId, connection.generation(), actionId, status, detail);
                    } else {
                        log.warn("Ignoring host_action_result for {} without an active action ledger", agentId);
                    }
                }
                default -> log.warn("Unknown message type from agent {}: {}", agentId, type);
            }
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException dbFailure) {
            throw dbFailure;
        } catch (Exception e) {
            log.error("Error processing agent {} message: {}", agentId, e.getMessage(), e);
        }
    }

    private boolean ownsTerminal(WebSocketSession session, String agentId, String terminalId) {
        Connection connection = connections.get(session);
        return terminalHandler != null && connection != null
                && terminalHandler.isSessionOwnedByAgent(terminalId, agentId, connection.generation(), connection.id());
    }

    public boolean dispatchJob(String agentId, Job job, String scriptContent, int timeoutSeconds) {
        if (job.getTargetGeneration() == null) return false;
        // Compatibility: UNKNOWN must never look like a safe dispatch failure to old callers.
        return dispatchJob(agentId, job, scriptContent, timeoutSeconds, job.getTargetGeneration(),
                job.isBoundRequired()) != DispatchOutcome.NOT_SENT;
    }

    public DispatchOutcome dispatchJob(String agentId, Job job, String scriptContent, int timeoutSeconds,
                                       long expectedGeneration, boolean boundRequired) {
        return dispatchJobWithTimeout(agentId, job, scriptContent, timeoutSeconds, expectedGeneration,
                boundRequired).outcome();
    }

    /** The task dispatch worker owns the budget through the actual, Tomcat-bounded write. */
    public DispatchResult dispatchJobDetailed(String agentId, Job job, String scriptContent, int timeoutSeconds,
                                              long expectedGeneration, boolean boundRequired) {
        return dispatchFenced(agentId, job, scriptContent, timeoutSeconds, expectedGeneration,
                boundRequired, new SendDeadline());
    }

    private DispatchResult dispatchJobWithTimeout(String agentId, Job job, String scriptContent, int timeoutSeconds,
                                                  long expectedGeneration, boolean boundRequired) {
        SendDeadline deadline = new SendDeadline();
        try {
            var send = socketWriters.submit(() -> dispatchFenced(agentId, job, scriptContent, timeoutSeconds,
                    expectedGeneration, boundRequired, deadline));
            return send.get(SEND_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            deadline.expire();
            if (rejectedDispatches != null) rejectedDispatches.increment();
            // The worker never started, so there is no send attempt. Only a concurrent duplicate
            // dispatch could already own this job; TaskServiceImpl submits each job once.
            boolean alreadyAttempted = sendLedger != null && sendLedger.hasAttempt(job.getId());
            return alreadyAttempted
                    ? DispatchResult.unknown(DispatchFailure.DUPLICATE_ATTEMPT, expectedGeneration, null, null)
                    : DispatchResult.notSent(DispatchFailure.QUEUE_SATURATED, expectedGeneration, null, null);
        } catch (Exception failure) {
            deadline.expire();
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // Never cancel: an interrupt-ignoring transport must keep its identity DB lock.
            // A timeout means the write may still be in flight, so it stays UNKNOWN.
            return DispatchResult.unknown(DispatchFailure.SEND_TIMEOUT, expectedGeneration, null, null);
        }
    }

    private DispatchResult dispatchFenced(String agentId, Job job, String scriptContent, int timeoutSeconds,
                                          long expectedGeneration, boolean boundRequired, SendDeadline deadline) {
        java.util.concurrent.atomic.AtomicBoolean marked = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            if (!deadline.open()) return DispatchResult.unknown(DispatchFailure.DEADLINE_EXPIRED);
            return connectionFence.withIdentity(agentId, identity -> {
                if (!deadline.open()) return DispatchResult.unknown(DispatchFailure.DEADLINE_EXPIRED);
                if (sendLedger.hasAttempt(job.getId())) {
                    return DispatchResult.unknown(DispatchFailure.DUPLICATE_ATTEMPT,
                            expectedGeneration, identity.generation(), null);
                }
                if (expectedGeneration <= 0 || identity.generation() != expectedGeneration) {
                    return DispatchResult.notSent(DispatchFailure.GENERATION_CHANGED,
                            expectedGeneration, identity.generation(), null);
                }
                if (!identity.active()) {
                    return DispatchResult.notSent(DispatchFailure.IDENTITY_INACTIVE,
                            expectedGeneration, identity.generation(), null);
                }
                WebSocketSession session = agentSessions.get(agentId);
                if (session == null) {
                    return DispatchResult.notSent(DispatchFailure.NOT_CONNECTED,
                            expectedGeneration, identity.generation(), null);
                }
                if (!validSessionLocked(session, agentId, identity)) {
                    return DispatchResult.notSent(DispatchFailure.SESSION_INVALID,
                            expectedGeneration, identity.generation(), null);
                }
                Connection connection = connections.get(session);
                if (connection == null) {
                    return DispatchResult.notSent(DispatchFailure.NOT_CONNECTED,
                            expectedGeneration, identity.generation(), null);
                }
                if (connection.generation() != expectedGeneration) {
                    return DispatchResult.notSent(DispatchFailure.GENERATION_CHANGED,
                            expectedGeneration, connection.generation(), connection.kind().name());
                }
                if (boundRequired && connection.kind() != WebSocketAuthInterceptor.AgentAuthKind.BOUND) {
                    return DispatchResult.notSent(DispatchFailure.LEGACY_BOUND_UNSUPPORTED,
                            expectedGeneration, connection.generation(), connection.kind().name());
                }
                try {
                    // Serialization is known-safe before claiming the irreversible send boundary.
                    String payload = objectMapper.writeValueAsString(Map.of("type", "execute", "jobId", job.getId(),
                            "taskId", job.getTaskId(), "script", scriptContent, "timeout", timeoutSeconds));
                    String attempt;
                    DispatchFailure denial = DispatchFailure.CLAIM_REJECTED;
                    try {
                        attempt = sendLedger.start(job.getId(), agentId, expectedGeneration, connection.id(),
                                connection.kind().name(), boundRequired, timeoutSeconds);
                    } catch (OpsAdmissionBusy busy) {
                        attempt = null;
                        denial = DispatchFailure.OPS_ADMISSION_BUSY;
                    }
                    if (attempt == null) {
                        return sendLedger.hasAttempt(job.getId())
                                ? DispatchResult.unknown(DispatchFailure.DUPLICATE_ATTEMPT,
                                        expectedGeneration, connection.generation(), connection.kind().name())
                                : DispatchResult.notSent(denial,
                                        expectedGeneration, connection.generation(), connection.kind().name());
                    }
                    marked.set(true);
                    // Timeout while waiting for identity/claim must not permit a future write.
                    // Passing this check is the write-entry boundary; the worker retains the
                    // fence through actual return even if the caller times out immediately after.
                    if (!deadline.open()) {
                        sendLedger.unknown(job.getId());
                        return DispatchResult.unknown(DispatchFailure.DEADLINE_EXPIRED);
                    }
                    session.sendMessage(new TextMessage(payload));
                    if (!deadline.open()) {
                        sendLedger.unknown(job.getId());
                        return DispatchResult.unknown(DispatchFailure.DEADLINE_EXPIRED);
                    }
                    return DispatchResult.sent();
                } catch (Exception failure) {
                    if (!marked.get()) throw new IllegalStateException("Send claim outcome unavailable", failure);
                    sendLedger.unknown(job.getId());
                    closeRejected(session);
                    return DispatchResult.unknown(DispatchFailure.SEND_FAILED);
                }
            });
        } catch (Exception failure) {
            // Commit acknowledgement may itself be lost. A DB exception cannot prove NOT_SENT.
            log.warn("Unresolved dispatch for job {}", job.getId(), failure);
            return DispatchResult.unknown(DispatchFailure.FENCE_FAILED);
        }
    }

    public boolean isAgentConnected(String agentId) {
        WebSocketSession session = agentSessions.get(agentId);
        return session != null && session.isOpen();
    }

    /** Transport observation only; dispatch must still validate the connection under its fence. */
    public boolean isAgentConnected(String agentId, long generation) {
        return terminalConnectionId(agentId, generation) != null;
    }

    /** True only for a live, authenticated BOUND connection, not merely an open socket. */
    public boolean isBoundConnected(String agentId) {
        WebSocketSession session = agentSessions.get(agentId);
        return session != null && validSessionInMemory(session, agentId);
    }

    public List<String> getConnectedAgentIds() {
        return agentSessions.entrySet().stream()
                .filter(e -> e.getValue().isOpen())
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * Writes one {@code host_action} frame on the authenticated, fenced connection.
     * Returns NOT_SENT only when no write was attempted; every possible write is UNKNOWN.
     */
    public HostActionSendOutcome sendHostAction(String agentId, String actionId, String action, long generation) {
        if (agentId == null || agentId.isBlank() || actionId == null || actionId.isBlank()
                || action == null || action.isBlank() || generation <= 0) return HostActionSendOutcome.NOT_SENT;
        SendDeadline deadline = new SendDeadline();
        try {
            var send = socketWriters.submit(() -> sendHostActionFenced(agentId, actionId, action, generation, deadline));
            return send.get(SEND_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            deadline.expire();
            if (rejectedDispatches != null) rejectedDispatches.increment();
            // The worker never started, so no frame can have reached the Agent.
            return HostActionSendOutcome.NOT_SENT;
        } catch (Exception failure) {
            deadline.expire();
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // A caller timeout cannot prove the blocking write stopped; never report it safe.
            return HostActionSendOutcome.UNKNOWN;
        }
    }

    private HostActionSendOutcome sendHostActionFenced(String agentId, String actionId, String action,
                                                       long expectedGeneration, SendDeadline deadline) {
        try {
            return connectionFence.withIdentity(agentId, identity -> {
                // The request row froze this generation. If the identity rotated or was
                // replaced before the frame left, the action must not reach the new Agent.
                if (!deadline.open()) return HostActionSendOutcome.UNKNOWN;
                if (identity.generation() != expectedGeneration) return HostActionSendOutcome.NOT_SENT;
                WebSocketSession session = agentSessions.get(agentId);
                if (session == null || !validSessionLocked(session, agentId, identity)) {
                    return HostActionSendOutcome.NOT_SENT;
                }
                Connection connection = connections.get(session);
                if (connection == null) return HostActionSendOutcome.NOT_SENT;
                try {
                    String payload = objectMapper.writeValueAsString(Map.of(
                            "type", "host_action",
                            "actionId", actionId,
                            "action", action,
                            "delaySeconds", 1));
                    if (!deadline.open()) return HostActionSendOutcome.NOT_SENT;
                    session.sendMessage(new TextMessage(payload));
                    return deadline.open() ? HostActionSendOutcome.SENT : HostActionSendOutcome.UNKNOWN;
                } catch (Exception failure) {
                    log.warn("Agent {} host action send failed: {}", agentId,
                            failure.getClass().getSimpleName());
                    closeRejected(session);
                    return HostActionSendOutcome.UNKNOWN;
                }
            });
        } catch (Exception failure) {
            log.warn("Unresolved host action send for agent {}", agentId, failure);
            return HostActionSendOutcome.UNKNOWN;
        }
    }

    /** Best-effort cancellation of one already-dispatched job; result remains authoritative. */
    public boolean cancelJob(String agentId, String jobId) {
        if (agentId == null || agentId.isBlank() || jobId == null || jobId.isBlank()) return false;
        try {
            return sendToAgent(agentId, objectMapper.writeValueAsString(
                    Map.of("type", "cancel", "jobId", jobId)));
        } catch (Exception unavailable) {
            log.warn("Cannot serialize cancel frame for agent {} job {}", agentId, jobId);
            return false;
        }
    }

    public boolean sendToAgent(String agentId, String jsonMessage) {
        return sendToAgent(agentId, jsonMessage, null, null, () -> true);
    }

    String terminalConnectionId(String agentId, long generation) {
        WebSocketSession session = agentSessions.get(agentId);
        if (session == null || !session.isOpen()) return null;
        Connection connection = connections.get(session);
        return connection != null && connection.generation() == generation && connection.expiry().isAfter(Instant.now())
                ? connection.id() : null;
    }

    boolean sendTerminalFrame(String agentId, long generation, String connectionId, String jsonMessage,
                              BooleanSupplier stillAttached) {
        return sendToAgent(agentId, jsonMessage, generation, connectionId, stillAttached);
    }

    void afterTerminalConnectionFenceRelease(Runnable callback) {
        connectionFence.afterRelease(callback);
    }

    private boolean sendToAgent(String agentId, String jsonMessage, Long generation, String connectionId,
                                BooleanSupplier stillAttached) {
        SendDeadline deadline = new SendDeadline();
        try {
            var send = socketWriters.submit(() -> {
                if (!deadline.open() || !stillAttached.getAsBoolean()) return false;
                return Boolean.TRUE.equals(connectionFence.withIdentity(agentId, identity -> {
                    if (!deadline.open()) return false;
                    WebSocketSession session = agentSessions.get(agentId);
                    if (session == null) return false;
                    if (generation != null) {
                        Connection connection = connections.get(session);
                        if (identity.generation() != generation || connection == null
                                || !connection.id().equals(connectionId)) return false;
                    }
                    if (!validSessionLocked(session, agentId, identity)) return false;
                    try {
                        if (!deadline.open() || !stillAttached.getAsBoolean()) return false;
                        session.sendMessage(new TextMessage(jsonMessage));
                        return deadline.open();
                    } catch (Exception failure) {
                        log.warn("Agent {} send rejected: {}", agentId, failure.getClass().getSimpleName());
                        closeRejected(session);
                        return false;
                    }
                }));
            });
            return send.get(SEND_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            deadline.expire();
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.error("Failed to send message to agent {}", agentId, e);
            return false;
        }
    }

    public void setTerminalHandler(TerminalWebSocketHandler handler) {
        this.terminalHandler = handler;
    }

    /** Test hook; production wiring uses the lazy field injection above to avoid a bean cycle. */
    void setHostActionService(HostActionService service) {
        this.hostActionService = service;
    }

    private boolean validSessionLocked(WebSocketSession session, String agentId,
                                       com.easyshell.server.service.HostIdentityService.Identity identity) {
        boolean valid = false;
        try {
            Connection connection = connections.get(session);
            Object authenticatedId = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_ID);
            Object kind = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND);
            Object attribute = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_BOUND_AGENT);
            if (agentId == null || !agentId.equals(authenticatedId) || !session.isOpen()
                    || agentSessions.get(agentId) != session || connection == null
                    || !identity.active() || identity.generation() != connection.generation()
                    || !connection.expiry().isAfter(Instant.now()) || kind != connection.kind()) {
                valid = false;
            } else if (kind == WebSocketAuthInterceptor.AgentAuthKind.LEGACY && attribute == null
                    && agentId.length() <= 64) {
                valid = jdbc.query("SELECT agent_id FROM agent_bound_key WHERE agent_id = ? LIMIT 1",
                        (rs, row) -> rs.getString(1), agentId).isEmpty();
            } else if (kind == WebSocketAuthInterceptor.AgentAuthKind.BOUND
                    && attribute instanceof WebSocketAuthInterceptor.BoundAgent bound
                    && bound.agentId().equals(agentId) && bound.generation() == connection.generation()
                    && bound.expiresAt() != null && bound.expiresAt().isAfter(Instant.now())) {
                valid = bound.expiresAt().equals(connection.expiry());
            }
            valid = valid && session.isOpen() && agentSessions.get(agentId) == session;
        } catch (Exception ignored) {
            // Identity lookup failure must not allow traffic.
        }
        if (!valid) {
            Connection connection = connections.remove(session);
            agentSessions.remove(agentId, session);
            reconcileAfterDisconnect(agentId, connection);
            closeRejected(session);
        }
        return valid;
    }

    private void reconcileAfterDisconnect(String agentId, Connection connection) {
        if (connection == null) return;
        connectionFence.afterCommitAndRelease(() -> {
            try {
                sendLedger.disconnected(agentId, connection.id());
            } catch (RuntimeException failure) {
                // Keep the socket removal or replacement effective. The durable lease can
                // recover an unresolved attempt without ever redispatching it.
                log.warn("Deferred disconnected send reconciliation for {}", agentId, failure);
            }
        });
    }

    private void closeRejected(WebSocketSession session) {
        Runnable close = () -> {
            try { session.close(CloseStatus.POLICY_VIOLATION); }
            catch (Exception ignored) { /* best effort */ }
        };
        if (connectionFence == null) close.run();
        else connectionFence.afterRelease(close);
    }

    static void configureBlockingSendTimeout(WebSocketSession session) {
        if (!applyBlockingSendTimeout(session)) {
            throw new IllegalStateException("Agent transport requires Tomcat bounded blocking writes");
        }
    }

    static boolean applyBlockingSendTimeout(WebSocketSession session) {
        if (!(session instanceof org.springframework.web.socket.adapter.NativeWebSocketSession nativeSession)
                || !(nativeSession.getNativeSession() instanceof org.apache.tomcat.websocket.WsSession tomcat)) {
            return false;
        }
        tomcat.getUserProperties().put(BLOCKING_SEND_TIMEOUT_PROPERTY, Long.valueOf(BLOCKING_SEND_TIMEOUT_MILLIS));
        tomcat.getUserProperties().put("org.apache.tomcat.websocket.SESSION_CLOSE_TIMEOUT", Long.valueOf(1000));
        tomcat.getUserProperties().put("org.apache.tomcat.websocket.ABNORMAL_SESSION_CLOSE_SEND_TIMEOUT", Long.valueOf(100));
        return true;
    }

    @jakarta.annotation.PreDestroy
    public void stopSocketWriters() {
        socketWriters.shutdownNow();
    }

    public void setFileProxyService(FileProxyService service) {
        this.fileProxyService = service;
    }

    private String extractAgentId(WebSocketSession session) {
        Object attr = session.getAttributes().get(WebSocketAuthInterceptor.ATTR_AGENT_ID);
        if (attr instanceof String agentId && !agentId.isBlank()) {
            return agentId;
        }
        // Fallback for sessions established outside the interceptor (tests). Only the path
        // part may be used: the URI carries the query string too.
        java.net.URI uri = session.getUri();
        if (uri == null || uri.getPath() == null) {
            return null;
        }
        String path = uri.getPath();
        String last = path.substring(path.lastIndexOf('/') + 1);
        return last.isBlank() ? null : last;
    }
}
