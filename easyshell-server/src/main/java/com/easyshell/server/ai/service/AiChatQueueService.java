package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.model.vo.AiChatQueueSendNowResult;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durable follow-up queue. The server owns ordering and dispatch; clients may display, edit and
 * take items, but only one dispatcher may claim an item. A stable idempotency key per row keeps
 * crash recovery at-most-once through the existing submission ledger.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiChatQueueService {
    static final int MAX_PER_SESSION = 20;
    static final int MAX_REQUEST_BYTES = 256 * 1024;
    private static final int MAX_ATTEMPTS = 5;
    private static final long GRACE_MILLIS = 1_500;

    private final AiChatQueueRepository queue;
    private final AiChatSessionRepository sessions;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final AiChatSubmissionService submissions;
    private final AtomicBoolean dispatching = new AtomicBoolean(false);
    private volatile boolean schemaWarningLogged;

    public AiChatQueueItemVO enqueue(AiChatRequest request, Long userId, String sourceIp) {
        users.requireActive(userId);
        if (request == null || request.getSessionId() == null || request.getSessionId().isBlank()) {
            throw new BusinessException(400, "Queue requires an existing chat session");
        }
        String sessionId = request.getSessionId();
        var session = sessions.findById(sessionId).orElseThrow(() -> new BusinessException(404, "会话不存在"));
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
        return queue.list(userId, sessionId).stream().map(this::toVO).toList();
    }

    public void remove(long id, Long userId) {
        users.requireActive(userId);
        if (queue.delete(id, userId) == 0) throw new BusinessException(404, "排队消息不存在");
    }

    public AiChatQueueItemVO edit(long id, Long userId, String message) {
        users.requireActive(userId);
        if (message == null || message.isBlank()) throw new BusinessException(400, "消息不能为空");
        var row = queue.find(id, userId).orElseThrow(() -> new BusinessException(404, "排队消息不存在"));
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

    /** Atomically hand an item to the visible client so it can stream the run itself. */
    public AiChatRequest take(long id, Long userId) {
        users.requireActive(userId);
        var row = queue.find(id, userId).orElseThrow(() -> new BusinessException(404, "排队消息不存在"));
        if (!queue.take(id, userId)) throw new BusinessException(409, "该消息已被发送或正在发送");
        AiChatRequest request = readRequest(row);
        request.setSessionId(row.sessionId());
        return request;
    }

    /** Promote a pending item to the next dispatcher tick without taking it client-side. */
    public void dispatchNow(long id, Long userId) {
        users.requireActive(userId);
        if (queue.dispatchNow(id, userId) == 0) {
            throw new BusinessException(409, "该消息已被发送或正在发送");
        }
    }

    /**
     * MD-1 send-now. One request, no queue→steer conversion, no history write and no
     * row deletion while the conversation is busy:
     * <ul>
     *   <li>an unfinished run keeps the row PENDING and returns {@code QUEUED_AFTER_RUN};</li>
     *   <li>a WAITING/READY/RESUMING continuation claims the row synchronously and
     *       starts the new run (the existing start path cancels the question);</li>
     *   <li>an idle session hands the row to the server dispatcher.</li>
     * </ul>
     * Every row is a queue row in MD-1 because the delivery column does not exist yet.
     */
    public AiChatQueueSendNowResult sendNow(long id, Long userId) {
        users.requireActive(userId);
        var row = queue.find(id, userId).orElse(null);
        if (row == null) return AiChatQueueSendNowResult.rejected(id, "排队消息不存在");
        if (!"PENDING".equals(row.state())) {
            return AiChatQueueSendNowResult.rejected(id, "只有待发送的消息可以立即发送");
        }
        String sessionId = row.sessionId();
        if (queue.hasUnfinishedRun(sessionId)) {
            return AiChatQueueSendNowResult.queuedAfterRun(id, sessionId, "当前回答结束后发送");
        }
        if (queue.hasActiveContinuation(sessionId)) {
            if (!queue.claimQueue(id)) {
                return AiChatQueueSendNowResult.rejected(id, "该消息已被发送或正在发送");
            }
            var dispatched = dispatchOne(row);
            if (dispatched != null && "ASSOCIATED".equals(dispatched.status())) {
                return AiChatQueueSendNowResult.dispatched(id, dispatched.runId(), sessionId);
            }
            return AiChatQueueSendNowResult.rejected(id, waitingDispatchFailureReason(id, userId));
        }
        if (queue.dispatchNow(id, userId) == 0) {
            return AiChatQueueSendNowResult.rejected(id, "该消息已被发送或正在发送");
        }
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

    public void complete(long id, Long userId) {
        users.requireActive(userId);
        queue.find(id, userId).orElseThrow(() -> new BusinessException(404, "排队消息不存在"));
        queue.complete(id);
    }

    public void release(long id, Long userId) {
        users.requireActive(userId);
        queue.find(id, userId).orElseThrow(() -> new BusinessException(404, "排队消息不存在"));
        queue.release(id, Instant.now().plusSeconds(2), "客户端发送未完成，已回到队列");
    }

    public void retry(long id, Long userId) {
        users.requireActive(userId);
        if (queue.retry(id, userId) == 0) throw new BusinessException(409, "只有失败的消息可以重试");
    }

    /**
     * Dispatches due items for sessions with no live run. One item per session per tick preserves
     * order; the stable submission key makes stale-SENDING recovery safe.
     */
    @Scheduled(fixedDelayString = "${easyshell.chat.queue-dispatch-interval-ms:2000}", initialDelay = 5000)
    public void dispatchDue() {
        if (!dispatching.compareAndSet(false, true)) return;
        try {
            queue.recoverStaleSending(Instant.now().minusSeconds(600));
            Set<String> visited = new HashSet<>();
            for (var row : queue.due(Instant.now(), 20)) {
                if (!visited.add(row.sessionId())) continue;
                try {
                    if (queue.hasActiveRun(row.sessionId())) continue;
                } catch (DataAccessException unavailable) {
                    if (!schemaWarningLogged) {
                        schemaWarningLogged = true;
                        log.warn("Chat queue dispatch skipped: run snapshot or continuation table unavailable");
                    }
                    return;
                }
                if (!queue.claimQueue(row.id())) continue;
                dispatchOne(row);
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

    private AiChatSubmissionService.Result dispatchOne(AiChatQueueRepository.Row row) {
        String key = "chat-queue-" + String.format("%019d", row.id());
        try {
            AiChatRequest request = readRequest(row);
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
            if (retryable(rejected.getCode()) && row.attempts() + 1 < MAX_ATTEMPTS) {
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

    private AiChatQueueItemVO toVO(AiChatQueueRepository.Row row) {
        String message = "";
        try {
            var node = json.readTree(row.requestJson());
            message = node.path("message").asText("");
        } catch (Exception ignored) {
            // Keep the row visible so the owner can delete it.
        }
        return new AiChatQueueItemVO(row.id(), row.sessionId(), message, row.state(), row.attempts(),
                row.lastError(), row.createdAt() == null ? null : row.createdAt().toString());
    }
}
