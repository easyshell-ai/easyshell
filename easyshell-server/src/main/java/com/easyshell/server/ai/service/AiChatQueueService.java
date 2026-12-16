package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.model.vo.AiChatQueueSendNowResult;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Durable follow-up queue. The server owns ordering and dispatch; clients may display,
 * edit and take items, but only one dispatcher may claim an item. A stable idempotency key
 * per row keeps crash recovery at-most-once through the existing submission ledger.
 *
 * <p>Steer rows are never dispatched here. The queue is woken by
 * {@link ChatRunEndedEvent} and sends exactly one queue row per session/run.</p>
 */
@Slf4j
@Service
public class AiChatQueueService implements DisposableBean {
    static final int MAX_PER_SESSION = 20;
    static final int MAX_REQUEST_BYTES = 256 * 1024;
    private static final int MAX_ATTEMPTS = 5;
    private static final long GRACE_MILLIS = 1_500;

    private final AiChatQueueRepository queue;
    private final AiChatSessionRepository sessions;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final AiChatSubmissionService submissions;
    private final SessionDeliveryGate gate;
    private final TaskScheduler scheduler;
    private final AtomicBoolean dispatching = new AtomicBoolean(false);
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, ScheduledFuture<?>> scheduled = new ConcurrentHashMap<>();
    private volatile boolean schemaWarningLogged;

    @Value("${easyshell.chat.queue-wake-delay-ms:300}")
    private long wakeDelayMs = 300;
    @Value("${easyshell.chat.queue-stop-delay-ms:2000}")
    private long stopDelayMs = 2_000;

    /** Isolated-test constructor: no in-memory run gate, no wake scheduler. */
    public AiChatQueueService(AiChatQueueRepository queue, AiChatSessionRepository sessions,
                              LiteUserAccess users, ObjectMapper json, AiChatSubmissionService submissions) {
        this(queue, sessions, users, json, submissions, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiChatQueueService(AiChatQueueRepository queue, AiChatSessionRepository sessions,
                              LiteUserAccess users, ObjectMapper json, AiChatSubmissionService submissions,
                              SessionDeliveryGate gate,
                              @Qualifier("chatDeliveryTaskScheduler") TaskScheduler scheduler) {
        this.queue = queue;
        this.sessions = sessions;
        this.users = users;
        this.json = json;
        this.submissions = submissions;
        this.gate = gate != null ? gate : new SessionDeliveryGate(null, queue, sessions);
        this.scheduler = scheduler;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AiChatQueueItemVO enqueue(AiChatRequest request, Long userId, String sourceIp) {
        users.requireActive(userId);
        if (request == null || request.getSessionId() == null || request.getSessionId().isBlank()) {
            throw new BusinessException(400, "Queue requires an existing chat session");
        }
        if (request.getAutoApprove() != null) throw new BusinessException(400, "AUTO_APPROVE_NEW_SUBMISSION_REQUIRED");
        String sessionId = request.getSessionId();
        var session = sessions.findByIdForUpdate(sessionId)
                .orElseThrow(() -> new BusinessException(404, "会话不存在"));
        queue.requireUserDelivery(sessionId);
        if (!Objects.equals(session.getUserId(), userId)) throw new BusinessException(403, "无权操作该会话");
        if (session.getParentSessionId() != null) throw new BusinessException(400, "子 Agent 会话只读，不能排队发送");
        String message = request.getMessage();
        if (message == null || message.isBlank()) throw new BusinessException(400, "消息不能为空");
        request.setSessionId(sessionId);
        request.setMessage(message.trim());
        if (queue.pendingCount(sessionId, userId) >= MAX_PER_SESSION) {
            throw new BusinessException(429, "单会话排队上限为 " + MAX_PER_SESSION + " 条");
        }
        String jsonRequest;
        try {
            jsonRequest = json.writeValueAsString(request);
        } catch (Exception invalid) {
            throw new BusinessException(400, "无法保存排队消息");
        }
        if (jsonRequest.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_REQUEST_BYTES) {
            throw new BusinessException(400, "排队消息过大");
        }
        long id = queue.insert(sessionId, userId, sourceIp, jsonRequest, Instant.now().plusMillis(GRACE_MILLIS));
        return toVO(queue.find(id, userId).orElseThrow(() -> new BusinessException(409, "排队消息已变化")));
    }

    public List<AiChatQueueItemVO> list(Long userId, String sessionId) {
        users.requireActive(userId);
        return queue.list(userId, sessionId, true).stream().map(this::toVO).toList();
    }

    private AiChatQueueRepository.Row userItem(long id, long userId) {
        var row = queue.find(id, userId).orElseThrow(() -> new BusinessException(404, "排队消息不存在"));
        if (row.reportSteer() || queue.isSubagentReport(id)) {
            throw new BusinessException(409, "Background reports are delivered automatically");
        }
        return row;
    }

    @Transactional
    public void remove(long id, Long userId) {
        users.requireActive(userId);
        var row = userItem(id, userId);
        lockSession(row.sessionId());
        if (queue.delete(id, userId) == 0) {
            throw new BusinessException(404, "消息已被消费，请刷新队列");
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AiChatQueueItemVO edit(long id, Long userId, String message) {
        users.requireActive(userId);
        if (message == null || message.isBlank()) throw new BusinessException(400, "消息不能为空");
        var row = userItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能编辑");
        }
        lockForDelivery(row.sessionId());
        AiChatRequest request = readRequest(row);
        request.setMessage(message.trim());
        try {
            if (queue.edit(id, userId, json.writeValueAsString(request)) == 0) {
                throw new BusinessException(409, "只有待发送的消息可以编辑");
            }
        } catch (BusinessException rejected) {
            throw rejected;
        } catch (Exception invalid) {
            throw new BusinessException(400, "无法保存排队消息");
        }
        return toVO(queue.find(id, userId).orElseThrow(() -> new BusinessException(404, "排队消息不存在")));
    }

    /** Atomically hand a queue item to the visible client so it can stream the run itself. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AiChatRequest take(long id, Long userId) {
        users.requireActive(userId);
        var row = userItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能由客户端领取");
        }
        lockForDelivery(row.sessionId());
        if (!queue.take(id, userId)) throw new BusinessException(409, "该消息已被发送或正在发送");
        AiChatRequest request = readRequest(row);
        request.setSessionId(row.sessionId());
        return request;
    }

    /** Promote a pending queue item to the next dispatcher tick without taking it client-side. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void dispatchNow(long id, Long userId) {
        users.requireActive(userId);
        var row = userItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能立即派发");
        }
        lockForDelivery(row.sessionId());
        if (queue.dispatchNow(id, userId) == 0) {
            throw new BusinessException(409, "该消息已被发送或正在发送");
        }
        wake(row.sessionId(), 0);
    }

    /**
     * MD-3/MD-4 send-now:
     * <ul>
     *   <li>steer rows are rejected with {@code ALREADY_STEER};</li>
     *   <li>an OPEN run promotes a queue row to steer (attachments stay queued);</li>
     *   <li>a waiting question claims the queue row synchronously and starts a new run
     *       (the existing start path cancels the question);</li>
     *   <li>an idle session promotes the row and wakes the server dispatcher;</li>
     *   <li>everything else is a 409 rejection and leaves the row untouched.</li>
     * </ul>
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AiChatQueueSendNowResult sendNow(long id, Long userId) {
        users.requireActive(userId);
        var initial = queue.find(id, userId).orElse(null);
        if (initial == null) return AiChatQueueSendNowResult.rejected(id, "排队消息不存在");
        SessionDeliveryGate.Decision decision = gate.evaluateLocked(initial.sessionId());
        var row = queue.find(id, userId).orElse(null);
        if (row == null) return AiChatQueueSendNowResult.rejected(id, "排队消息不存在");
        if (row.reportSteer() || queue.isSubagentReport(id)) {
            return AiChatQueueSendNowResult.rejected(id, "Background reports are delivered automatically");
        }
        if (!initial.sessionId().equals(row.sessionId()) || queue.investigation(row.sessionId())) {
            return AiChatQueueSendNowResult.rejected(id, AiChatQueueRepository.INVESTIGATION_PROTECTED);
        }
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            return AiChatQueueSendNowResult.rejected(id, "steer", "ALREADY_STEER: 该消息已经是插话");
        }
        if (!"PENDING".equals(row.state())) {
            return AiChatQueueSendNowResult.rejected(id, "只有待发送的消息可以立即发送");
        }
        String sessionId = row.sessionId();

        if (decision.unfinishedRun()) {
            boolean attachments = hasAttachments(row);
            if (decision.canSteer() && !attachments && !ChatSteerService.separateTurn(readRequest(row))
                    && !sessionId.startsWith("ops_incident_") && decision.session().getReviewIncidentRef() == null) {
                if (queue.promoteToSteer(id, userId) == 0) {
                    return AiChatQueueSendNowResult.rejected(id, "该消息已被发送或正在发送");
                }
                return AiChatQueueSendNowResult.steer(id, sessionId);
            }
            return AiChatQueueSendNowResult.queuedAfterRun(id, sessionId,
                    attachments ? "含附件的消息将在当前回答结束后发送" : "当前回答结束后发送");
        }

        if (decision.waitingAnswer()) {
            if (!queue.claimQueue(id)) {
                return AiChatQueueSendNowResult.rejected(id, "该消息已被发送或正在发送");
            }
            var dispatched = dispatchOne(row);
            if (dispatched != null && "ASSOCIATED".equals(dispatched.status())) {
                return AiChatQueueSendNowResult.dispatched(id, dispatched.runId(), dispatched.sessionId());
            }
            return AiChatQueueSendNowResult.rejected(id, waitingDispatchFailureReason(id, userId));
        }

        if (!decision.canDispatch()) {
            return AiChatQueueSendNowResult.rejected(id, decision.reason());
        }
        if (queue.dispatchNow(id, userId) == 0) {
            return AiChatQueueSendNowResult.rejected(id, "该消息已被发送或正在发送");
        }
        wake(sessionId, 0);
        return AiChatQueueSendNowResult.dispatched(id, null, sessionId);
    }

    /**
     * The waiting-question start path may already have cancelled the question before a
     * later failure. Never promise a plain "retry later" without saying that; use the
     * row's final state to distinguish a released row from a failed one.
     */
    private String waitingDispatchFailureReason(long id, Long userId) {
        String state = queue.find(id, userId).map(AiChatQueueRepository.Row::state).orElse(null);
        if ("PENDING".equals(state)) {
            return "立即发送失败，消息已回到队列；等待中的提问可能已取消，请查看队列状态";
        }
        if ("FAILED".equals(state)) {
            return "立即发送失败，消息已标记失败；等待中的提问可能已取消，请查看队列状态";
        }
        return "立即发送失败，请查看队列状态；等待中的提问可能已取消";
    }

    @Transactional
    public void complete(long id, Long userId) {
        users.requireActive(userId);
        var row = userItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能由客户端完成");
        }
        lockSession(row.sessionId());
        queue.complete(id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void release(long id, Long userId) {
        users.requireActive(userId);
        var row = userItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能由客户端释放");
        }
        lockForDelivery(row.sessionId());
        queue.release(id, Instant.now().plusSeconds(2), "客户端发送未完成，已回到队列");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void retry(long id, Long userId) {
        users.requireActive(userId);
        var row = userItem(id, userId);
        if (AiChatQueueRepository.DELIVERY_STEER.equals(row.delivery())
                && ChatSteerService.isUnretryableSendingFailure(row.lastError())) {
            throw new BusinessException(409, "插话已写入历史，不能再次发送；请重新发送一条消息");
        }
        lockForDelivery(row.sessionId());
        if (queue.retry(id, userId) == 0) throw new BusinessException(409, "只有失败的消息可以重试");
        wake(row.sessionId(), 0);
    }

    private void lockSession(String sessionId) {
        sessions.findByIdForUpdate(sessionId).orElseThrow(() -> new BusinessException(404, "会话不存在"));
    }

    private void lockForDelivery(String sessionId) {
        lockSession(sessionId);
        queue.requireUserDelivery(sessionId);
    }

    /**
     * Fallback polling only. The normal path is a run-end wake; this catches lost
     * wakeups and restart windows. One queue row per session per tick, never a steer.
     */
    @Scheduled(fixedDelayString = "${easyshell.chat.queue-dispatch-interval-ms:5000}", initialDelay = 5000)
    public void dispatchDue() {
        if (!dispatching.compareAndSet(false, true)) return;
        try {
            queue.recoverStaleSending(Instant.now().minusSeconds(600));
            Set<String> visited = new HashSet<>();
            for (var row : queue.due(Instant.now(), 20)) {
                if (!visited.add(row.sessionId())) continue;
                try {
                    dispatchSession(row.sessionId());
                } catch (DataAccessException unavailable) {
                    if (!schemaWarningLogged) {
                        schemaWarningLogged = true;
                        log.warn("Chat queue dispatch skipped: run snapshot or continuation table unavailable");
                    }
                    return;
                } catch (RuntimeException failure) {
                    log.warn("Chat queue session dispatch skipped: {}",
                            failure.getClass().getSimpleName());
                }
            }
        } catch (DataAccessException unavailable) {
            if (!schemaWarningLogged) {
                schemaWarningLogged = true;
                log.warn("Chat queue dispatch skipped: queue schema unavailable");
            }
        } catch (RuntimeException failure) {
            log.warn("Chat queue dispatch tick failed: {}", failure.getMessage());
        } finally {
            dispatching.set(false);
        }
    }

    /** Send at most one queue row for a session. Concurrent ticks are coalesced. */
    public void dispatchSession(String sessionId) {
        if (sessionId == null || !inFlight.add(sessionId)) return;
        try {
            var row = gate.claimNextQueue(sessionId, Instant.now());
            if (row != null) dispatchOne(row);
        } finally {
            inFlight.remove(sessionId);
        }
    }

    @EventListener
    @Order(10)
    public void onRunEnded(ChatRunEndedEvent event) {
        if (event.waitingInput() || "WAITING_INPUT".equals(event.status())) return;
        wake(event.sessionId(), event.stoppedByUser() ? stopDelayMs : wakeDelayMs);
    }

    /** Schedule immediate single-dispatcher wake for a session (used by sub-agent report delivery). */
    public void wakeNow(String sessionId) {
        wake(sessionId, 0);
    }

    private void wake(String sessionId, long delayMs) {
        if (scheduler == null || sessionId == null) return;
        AtomicReference<ScheduledFuture<?>> current = new AtomicReference<>();
        ScheduledFuture<?> future;
        try {
            future = scheduler.schedule(() -> {
                ScheduledFuture<?> mine = current.get();
                if (mine != null) scheduled.remove(sessionId, mine);
                try {
                    dispatchSession(sessionId);
                } catch (RuntimeException failure) {
                    log.warn("Chat queue wake failed: {}", failure.getClass().getSimpleName());
                }
            }, Instant.now().plusMillis(Math.max(0, delayMs)));
        } catch (RuntimeException unavailable) {
            log.warn("Chat queue wake scheduling skipped: {}", unavailable.getClass().getSimpleName());
            return;
        }
        if (future == null) return;
        current.set(future);
        ScheduledFuture<?> previous = scheduled.put(sessionId, future);
        if (previous != null) previous.cancel(false);
    }

    @Override
    public void destroy() {
        for (ScheduledFuture<?> future : scheduled.values()) future.cancel(false);
        scheduled.clear();
    }

    private AiChatSubmissionService.Result dispatchOne(AiChatQueueRepository.Row row) {
        String key = "chat-queue-" + String.format("%019d", row.id());
        try {
            var report = queue.reportContext(row);
            AiChatRequest request;
            if (report.isPresent()) {
                // A legacy queue payload may be editable or carry tools and explicit selections.
                // Rebuild only the outbox context, without any site or execution capabilities.
                request = new AiChatRequest();
                request.setMessage(report.get());
                request.setSkipPlanning(true);
                request.setEnableTools(false);
            } else {
                // The short dispatcher claim committed before this call. Recheck before the ledger.
                queue.requireUserDelivery(row.sessionId());
                request = readRequest(row);
                request.setQueuedChat(true);
            }
            request.setSessionId(row.sessionId());
            var result = submissions.submit(request, row.userId(), key,
                    row.sourceIp() == null || row.sourceIp().isBlank() ? "ai-chat-queue" : row.sourceIp());
            if ("ASSOCIATED".equals(result.status())) {
                queue.complete(row.id());
                return result;
            }
            queue.fail(row.id(), "发送结果未知，已停止自动重派以避免重复执行");
            return result;
        } catch (BusinessException rejected) {
            if (!AiChatQueueRepository.INVESTIGATION_PROTECTED.equals(rejected.getMessage())
                    && retryable(rejected.getCode()) && row.attempts() + 1 < MAX_ATTEMPTS) {
                queue.release(row.id(), Instant.now().plusSeconds(backoffSeconds(row.attempts())), rejected.getMessage());
            } else {
                queue.fail(row.id(), rejected.getMessage());
            }
            return null;
        } catch (Exception failure) {
            log.warn("Queued chat dispatch failed for item {}: {}", row.id(), failure.getClass().getSimpleName());
            queue.fail(row.id(), "自动发送失败，请手动重试");
            return null;
        }
    }

    private boolean retryable(int code) {
        return code == 409 || code == 423 || code == 425 || code == 429 || code == 503;
    }

    private long backoffSeconds(int attempts) {
        return Math.min(60L, 2L << Math.min(attempts, 4));
    }

    private AiChatRequest readRequest(AiChatQueueRepository.Row row) {
        try {
            return json.readValue(row.requestJson(), AiChatRequest.class);
        } catch (Exception invalid) {
            throw new BusinessException(400, "排队消息内容无效");
        }
    }

    private boolean hasAttachments(AiChatQueueRepository.Row row) {
        try {
            var node = json.readTree(row.requestJson()).path("attachmentIds");
            return node.isArray() && node.size() > 0;
        } catch (Exception invalid) {
            return false;
        }
    }

    private AiChatQueueItemVO toVO(AiChatQueueRepository.Row row) {
        String message = "";
        try {
            var node = json.readTree(row.requestJson());
            message = node.path("message").asText("");
        } catch (Exception ignored) {
            // Keep the row visible so the owner can delete it.
        }
        return new AiChatQueueItemVO(row.id(), row.sessionId(), message, row.state(), row.delivery(),
                row.attempts(), row.lastError(), row.createdAt() == null ? null : row.createdAt().toString());
    }
}
