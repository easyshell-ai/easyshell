package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.dto.AiChatRequest.CancelQuestion;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.model.vo.AiChatQueueSendNowResult;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.service.AiChatQueueRepository.Claim;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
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
    private static final int MAX_ATTEMPTS = 5;
    private static final int DISPATCH_PAGE = 20;
    private static final long GRACE_MILLIS = 1_500;

    private final AiChatQueueRepository queue;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final AiChatSubmissionService submissions;
    private final SessionDeliveryGate gate;
    private final TaskScheduler scheduler;
    private final AiChatContinuationService continuations;
    private final TransactionOperations claimTransaction;
    private final AtomicBoolean dispatching = new AtomicBoolean(false);
    private AiChatQueueRepository.StaleCursor staleCursor;
    private long dueCursor;
    private Instant dueCutoff;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, ScheduledFuture<?>> scheduled = new ConcurrentHashMap<>();
    private volatile boolean schemaWarningLogged;

    @Value("${easyshell.chat.queue-wake-delay-ms:300}")
    private long wakeDelayMs = 300;
    @Value("${easyshell.chat.queue-stop-delay-ms:2000}")
    private long stopDelayMs = 2_000;

    /** Isolated-test constructor: no in-memory run gate, no wake scheduler. */
    public AiChatQueueService(AiChatQueueRepository queue,
                              LiteUserAccess users, ObjectMapper json, AiChatSubmissionService submissions) {
        this(queue, users, json, submissions, null, null);
    }

    public AiChatQueueService(AiChatQueueRepository queue,
                              LiteUserAccess users, ObjectMapper json, AiChatSubmissionService submissions,
                              SessionDeliveryGate gate, TaskScheduler scheduler) {
        this(queue, users, json, submissions, gate, scheduler, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiChatQueueService(AiChatQueueRepository queue,
                              LiteUserAccess users, ObjectMapper json, AiChatSubmissionService submissions,
                              SessionDeliveryGate gate, @Qualifier("chatDeliveryTaskScheduler") TaskScheduler scheduler,
                              AiChatContinuationService continuations, PlatformTransactionManager transactions) {
        this.queue = queue;
        this.users = users;
        this.json = json;
        this.submissions = submissions;
        this.gate = gate != null ? gate : new SessionDeliveryGate(null, queue);
        this.scheduler = scheduler;
        this.continuations = continuations;
        if (transactions == null) {
            this.claimTransaction = TransactionOperations.withoutTransaction();
        } else {
            var claim = new TransactionTemplate(transactions);
            claim.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            claim.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            this.claimTransaction = claim;
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AiChatQueueItemVO enqueue(AiChatRequest request, Long userId, String sourceIp) {
        users.requireActive(userId);
        if (request == null || request.getSessionId() == null || request.getSessionId().isBlank()) {
            throw new BusinessException(400, "Queue requires an existing chat session");
        }
        if (request.getAutoApprove() != null) throw new BusinessException(400, "AUTO_APPROVE_NEW_SUBMISSION_REQUIRED");
        String sessionId = request.getSessionId();
        lockForDelivery(sessionId, userId);
        String message = request.getMessage();
        if (message == null || message.isBlank()) throw new BusinessException(400, "消息不能为空");
        return AiChatQueueAdmission.admit(queue, json, AiChatQueueRepository.DELIVERY_QUEUE, sessionId, userId,
                request, input -> insertQueued(input, userId, sourceIp));
    }

    private AiChatQueueItemVO insertQueued(AiChatRequest request, Long userId, String sourceIp) {
        String sessionId = request.getSessionId();
        if (queue.pendingCount(sessionId, userId) >= MAX_PER_SESSION) {
            throw new BusinessException(429, "单会话排队上限为 " + MAX_PER_SESSION + " 条");
        }
        String jsonRequest = AiChatQueueAdmission.encode(json, request);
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

    private AiChatQueueRepository.Row deliveryItem(long id, long userId) {
        var initial = userItem(id, userId);
        lockForDelivery(initial.sessionId(), userId);
        // The row may have been edited, promoted or consumed while we waited for the session.
        var row = userItem(id, userId);
        if (!initial.sessionId().equals(row.sessionId())) throw new BusinessException(409, "排队消息已变化");
        return row;
    }

    @Transactional
    public void remove(long id, Long userId) {
        users.requireActive(userId);
        var row = userItem(id, userId);
        queue.requireSession(row.sessionId());
        if (queue.delete(id, userId) == 0) {
            throw new BusinessException(404, "消息已被消费，请刷新队列");
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AiChatQueueItemVO edit(long id, Long userId, String message) {
        users.requireActive(userId);
        if (message == null || message.isBlank()) throw new BusinessException(400, "消息不能为空");
        var row = deliveryItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能编辑");
        }
        AiChatRequest request = readRequest(row);
        request.setMessage(message);
        if (queue.edit(id, userId, AiChatQueueAdmission.encode(json, request)) == 0) {
            throw new BusinessException(409, "只有待发送的消息可以编辑");
        }
        return toVO(queue.find(id, userId).orElseThrow(() -> new BusinessException(404, "排队消息不存在")));
    }

    /** Atomically hand a queue item to the visible client so it can stream the run itself. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AiChatRequest take(long id, Long userId) {
        users.requireActive(userId);
        var row = deliveryItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能由客户端领取");
        }
        if (!queue.take(id, userId)) throw new BusinessException(409, "该消息已被发送或正在发送");
        AiChatRequest request = readRequest(row);
        request.setSessionId(row.sessionId());
        return request;
    }

    /** Promote a pending queue item to the next dispatcher tick without taking it client-side. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void dispatchNow(long id, Long userId) {
        users.requireActive(userId);
        var row = deliveryItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能立即派发");
        }
        if (queue.dispatchNow(id, userId) == 0) {
            throw new BusinessException(409, "该消息已被发送或正在发送");
        }
        wake(row.sessionId(), 0);
    }

    public AiChatQueueSendNowResult sendNow(long id, Long userId) {
        return sendNow(id, userId, null);
    }

    /** Commit the short claim before submission takes the same session lock on its own connection. */
    public AiChatQueueSendNowResult sendNow(long id, Long userId, CancelQuestion cancel) {
        SendNow decision;
        try {
            decision = claimTransaction.execute(tx -> prepareSendNow(id, userId, cancel));
        } catch (ChatAdmissionRejection rejected) {
            return AiChatQueueSendNowResult.rejected(id, rejected.getMessage());
        }
        if (decision.reply() != null) return decision.reply();
        var dispatched = dispatchOne(decision.claim(), cancel);
        if (dispatched != null && "ASSOCIATED".equals(dispatched.status())) {
            return AiChatQueueSendNowResult.dispatched(id, dispatched.runId(), dispatched.sessionId());
        }
        return AiChatQueueSendNowResult.rejected(id, waitingDispatchFailureReason(id, userId));
    }

    private record SendNow(AiChatQueueSendNowResult reply, Claim claim) {
        SendNow(AiChatQueueSendNowResult reply) { this(reply, null); }
    }

    private SendNow prepareSendNow(long id, Long userId, CancelQuestion cancel) {
        users.requireActive(userId);
        var initial = queue.find(id, userId).orElse(null);
        if (initial == null) return new SendNow(AiChatQueueSendNowResult.rejected(id, "排队消息不存在"));
        SessionDeliveryGate.Decision decision = gate.evaluateLocked(initial.sessionId());
        var row = queue.find(id, userId).orElse(null);
        if (row == null) return new SendNow(AiChatQueueSendNowResult.rejected(id, "排队消息不存在"));
        if (row.reportSteer() || queue.isSubagentReport(id)) {
            return new SendNow(AiChatQueueSendNowResult.rejected(id, "Background reports are delivered automatically"));
        }
        if (!initial.sessionId().equals(row.sessionId()) || queue.investigation(row.sessionId())) {
            return new SendNow(AiChatQueueSendNowResult.rejected(id, AiChatQueueRepository.INVESTIGATION_PROTECTED));
        }
        AiChatQueueAdmission.requireRoot(decision.session(), row.sessionId(), userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            return new SendNow(AiChatQueueSendNowResult.rejected(id, "steer", "ALREADY_STEER: 该消息已经是插话"));
        }
        if (!"PENDING".equals(row.state())) {
            return new SendNow(AiChatQueueSendNowResult.rejected(id, "只有待发送的消息可以立即发送"));
        }
        String sessionId = row.sessionId();

        if (cancel != null || decision.waitingAnswer()) {
            if (cancel == null || !decision.waitingAnswer() || decision.unfinishedRun() || decision.stopWait()
                    || continuations == null) {
                throw AiChatContinuationService.waitConflict();
            }
            continuations.checkMessage(sessionId, userId, cancel);
            var claim = queue.claimQueue(row, true);
            if (claim == null) return new SendNow(AiChatQueueSendNowResult.rejected(id, "该消息已被发送或正在发送"));
            return new SendNow(null, claim);
        }

        if (!decision.unfinishedRun() && !decision.canDispatch()) {
            return new SendNow(AiChatQueueSendNowResult.rejected(id, decision.reason()));
        }
        var pending = decision.unfinishedRun() ? readRequest(row) : null;
        boolean attachments = pending != null && ChatSteerService.hasAttachments(pending);
        if (pending != null && decision.canSteer() && !attachments
                && !ChatSteerService.separateTurn(pending) && !queue.requiresReview(sessionId)) {
            if (queue.promoteToSteer(id, userId) == 0) {
                return new SendNow(AiChatQueueSendNowResult.rejected(id, "该消息已被发送或正在发送"));
            }
            return new SendNow(AiChatQueueSendNowResult.steer(id, sessionId));
        }
        // An accepted expedite survives a closing run. Its end event owns the wake in that case.
        if (queue.dispatchNow(id, userId) == 0) {
            return new SendNow(AiChatQueueSendNowResult.rejected(id, "该消息已被发送或正在发送"));
        }
        if (decision.unfinishedRun()) {
            return new SendNow(AiChatQueueSendNowResult.queuedAfterRun(id, sessionId,
                    attachments ? "含附件的消息将在当前回答结束后发送" : "当前回答结束后发送"));
        }
        wake(sessionId, 0);
        return new SendNow(AiChatQueueSendNowResult.dispatched(id, null, sessionId));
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
        queue.requireSession(row.sessionId());
        if (queue.completeTaken(id, userId) != 1) throw new BusinessException(409, "该消息未由客户端领取");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void release(long id, Long userId) {
        users.requireActive(userId);
        var row = deliveryItem(id, userId);
        if (!AiChatQueueRepository.DELIVERY_QUEUE.equals(row.delivery())) {
            throw new BusinessException(409, "插话不能由客户端释放");
        }
        if (queue.releaseTaken(id, userId) != 1) throw new BusinessException(409, "该消息未由客户端领取");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void retry(long id, Long userId) {
        users.requireActive(userId);
        var row = deliveryItem(id, userId);
        if (AiChatQueueRepository.DELIVERY_STEER.equals(row.delivery())) {
            throw new BusinessException(409, "Steer delivery cannot be retried");
        }
        if (queue.retry(id, userId) == 0) throw new BusinessException(409, "只有失败的消息可以重试");
        wake(row.sessionId(), 0);
    }

    private void lockForDelivery(String sessionId, long actor) {
        var session = queue.requireSession(sessionId);
        queue.requireUserDelivery(sessionId);
        AiChatQueueAdmission.requireRoot(session, sessionId, actor);
    }

    /**
     * Fallback polling only. The normal path is a run-end wake; this catches lost
     * wakeups and restart windows. One queue row per session per tick, never a steer.
     */
    @Scheduled(fixedDelayString = "${easyshell.chat.queue-dispatch-interval-ms:5000}", initialDelay = 5000)
    public void dispatchDue() {
        if (!dispatching.compareAndSet(false, true)) return;
        try {
            // A deleted session can block recovery indefinitely. Advance even if its lock fails.
            var stale = queue.staleSending(staleCursor, DISPATCH_PAGE);
            staleCursor = stale.next();
            for (var candidate : stale.claims()) {
                try {
                    reconcile(candidate, true);
                } catch (RuntimeException failure) {
                    log.warn("Chat queue recovery skipped for item {}: {}", candidate.row().id(),
                            failure.getClass().getSimpleName());
                }
            }
            // Keep a fixed deadline through a sweep so new arrivals cannot prevent wraparound.
            // This cursor selects sessions only; each claim still locks and reads the session head.
            if (dueCursor == 0) dueCutoff = Instant.now();
            var page = queue.dueAfter(dueCutoff, dueCursor, DISPATCH_PAGE);
            dueCursor = page.size() < DISPATCH_PAGE ? 0 : page.get(page.size() - 1).id();
            Set<String> visited = new HashSet<>();
            for (var row : page) {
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
            var claim = gate.claimNextQueue(sessionId, Instant.now());
            if (claim != null) dispatchOne(claim, null);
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

    private String reconcile(Claim claim, boolean stale) {
        return claimTransaction.execute(tx -> {
            queue.requireSession(claim.row().sessionId());
            return queue.reconcile(claim, stale);
        });
    }

    private AiChatSubmissionService.Result dispatchOne(Claim claim, CancelQuestion cancel) {
        var row = claim.row();
        AiChatSubmissionService.Result result;
        try {
            var report = queue.report(row);
            AiChatRequest request;
            if (report.isPresent()) {
                // A legacy queue payload may be editable or carry tools and explicit selections.
                // Rebuild only the outbox context, without any site or execution capabilities.
                request = SubagentTerminalNotificationService.parentRequest(report.get());
            } else {
                // The short dispatcher claim committed before this call. Recheck before the ledger.
                queue.requireUserDelivery(row.sessionId());
                request = readRequest(row);
                request.setQueuedChat(true);
                // Only this live send-now call can provide consent. Never trust stored queue JSON.
                request.setCancelQuestion(cancel);
            }
            request.setSessionId(row.sessionId());
            var binding = new AiChatSubmissionService.QueueBinding(claim, report.orElse(null), queue, busy -> {
                var next = Instant.now().plusSeconds(backoffSeconds(row.attempts()));
                if (queue.release(claim, next, busy.getMessage()) != 1) {
                    throw new IllegalStateException("Report claim lost during deferral");
                }
            });
            result = submissions.submit(request, row.userId(), AiChatSubmissionService.queueKey(row.id()),
                    row.sourceIp() == null || row.sourceIp().isBlank() ? "ai-chat-queue" : row.sourceIp(), binding);
        } catch (AiChatService.ReportDeferred deferred) {
            // The exact claim was already returned in the reservation release transaction.
            return null;
        } catch (BusinessException rejected) {
            claimTransaction.executeWithoutResult(tx -> {
                var session = queue.requireSession(row.sessionId());
                if (retryable(rejected.getCode()) && row.attempts() + 1 < MAX_ATTEMPTS
                        && session.id().equals(row.sessionId()) && !session.archived()
                        && session.owner() == row.userId() && session.parentId() == null
                        && !queue.isSubagentReport(row.id()) && !queue.investigation(row.sessionId())) {
                    queue.release(claim, Instant.now().plusSeconds(backoffSeconds(row.attempts())), rejected.getMessage());
                } else {
                    queue.fail(claim, rejected.getMessage());
                }
            });
            return null;
        } catch (Exception failure) {
            log.warn("Queued chat dispatch failed for item {}: {}", row.id(), failure.getClass().getSimpleName());
            result = null;
        }
        if (result != null && "ASSOCIATED".equals(result.status()) && row.sessionId().equals(result.sessionId())) {
            try {
                claimTransaction.executeWithoutResult(tx -> {
                    queue.requireSession(row.sessionId());
                    queue.complete(claim);
                });
            } catch (RuntimeException unavailable) {
                // Acceptance is durable. Leave SENDING for reconciliation, never offer a retry.
                log.warn("Chat queue acknowledgement deferred for item {}: {}", row.id(), unavailable.getClass().getSimpleName());
            }
            return result;
        }
        String run = reconcile(claim, false);
        return run == null ? null : new AiChatSubmissionService.Result("ASSOCIATED", false, run, row.sessionId(), null);
    }

    private boolean retryable(int code) {
        return code == 409 || code == 423 || code == 425 || code == 429 || code == 503;
    }

    private long backoffSeconds(int attempts) {
        return Math.min(60L, 2L << Math.min(attempts, 4));
    }

    private AiChatRequest readRequest(AiChatQueueRepository.Row row) {
        try {
            var request = json.readValue(row.requestJson(), AiChatRequest.class);
            // A stored draft is never a source of admission credentials, including on legacy take.
            request.setConnectorQueryIds(null);
            request.setCancelQuestion(null);
            request.setDeliveryKey(null);
            request.setExpectedRunId(null);
            return request;
        } catch (Exception invalid) {
            throw new BusinessException(400, "排队消息内容无效");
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
