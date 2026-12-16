package com.easyshell.server.ai.service;

import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.AiChatQueueRepository.SteerTarget;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Durable steer lifecycle:
 *
 * <ol>
 *   <li><b>Offer</b> inserts a {@code steer PENDING} row only while the top-level run's
 *       delivery state is OPEN, its turn actor matches the sender, and the session row lock
 *       is held. Anything else becomes a queue row in the same transaction.</li>
 *   <li><b>Phase A</b> selects steer PENDING rows {@code FOR UPDATE}, writes each original
 *       text through {@link AiLegacySessionWriter#saveUserMessage}, then marks the row
 *       SENDING. The caller appends the filtered text to the model messages after commit.</li>
 *   <li><b>Phase B</b> deletes SENDING rows only after a successful model return; callers
 *       then publish {@code STEER_APPLIED}.</li>
 *   <li>Any remaining PENDING row is converted by the run-end safety net; SENDING rows
 *       become FAILED and are never resent automatically.</li>
 * </ol>
 */
@Slf4j
@Service
public class ChatSteerService {
    static final int MAX_MESSAGE_CHARS = 20_000;
    static final String PENDING_ENDED_ERROR = "运行已结束，消息未送达";
    static final String SENDING_ENDED_ERROR = "运行已结束，插话已写入历史但未确认送达；禁止自动重发";
    static final String RESTART_PENDING_ERROR = "服务重启时运行已结束，消息未送达";
    static final String RESTART_SENDING_ERROR = "服务重启时插话已写入历史但未确认送达；禁止自动重发";

    static boolean isUnretryableSendingFailure(String error) {
        return SENDING_ENDED_ERROR.equals(error) || RESTART_SENDING_ERROR.equals(error);
    }

    private final AiChatQueueRepository queue;
    private final AiChatSessionRepository sessions;
    private final AiLegacySessionWriter writer;
    private final SessionDeliveryGate gate;
    private final AiChatRuns runs;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.ai.evidence.ChatEvidence chatEvidence;

    public ChatSteerService(AiChatQueueRepository queue, AiChatSessionRepository sessions,
                            AiLegacySessionWriter writer, SessionDeliveryGate gate,
                            AiChatRuns runs, LiteUserAccess users, ObjectMapper json) {
        this.queue = queue;
        this.sessions = sessions;
        this.writer = writer;
        this.gate = gate;
        this.runs = runs;
        this.users = users;
        this.json = json;
    }

    public record SteerItem(long rowId, long messageId, String text, String createdAt, boolean report) {
        public SteerItem(long rowId, long messageId, String text, String createdAt) {
            this(rowId, messageId, text, createdAt, false);
        }

        public SteerItem(long rowId, long messageId, String text) {
            this(rowId, messageId, text, null);
        }
    }

    public record SealedAssistant(Long messageId, String content,
                                  List<com.easyshell.server.ai.model.vo.AiChatSegmentVO> segments,
                                  String createdAt) { }

    public record ClaimResult(SealedAssistant sealedAssistant, List<SteerItem> steers) {
        public boolean isEmpty() { return steers == null || steers.isEmpty(); }
    }

    /** Check the transcript before accepting either a steer or a queue fallback. */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public AiChatQueueItemVO offer(String sessionId, AiChatRequest request, Long userId, String sourceIp) {
        users.requireActive(userId);
        if (request == null) throw new BusinessException(400, "消息不能为空");
        String message = request.getMessage();
        if (message == null || message.isBlank()) throw new BusinessException(400, "消息不能为空");
        message = message.trim();
        if (message.length() > MAX_MESSAGE_CHARS) throw new BusinessException(400, "消息过长");

        SessionDeliveryGate.Decision decision = gate.evaluateLocked(sessionId);
        AiChatSession session = decision.session();
        queue.requireUserDelivery(sessionId);
        if (!Objects.equals(session.getUserId(), userId)) throw new BusinessException(403, "无权操作该会话");
        if (session.getParentSessionId() != null) throw new BusinessException(400, "子 Agent 会话只读，不能发送插话");
        AiSessionAccess.requireUserWritable(session);
        if (queue.pendingCount(sessionId, userId) >= AiChatQueueService.MAX_PER_SESSION) {
            throw new BusinessException(429, "单会话排队上限为 " + AiChatQueueService.MAX_PER_SESSION + " 条");
        }

        request.setSessionId(sessionId);
        request.setMessage(message);
        boolean resourceSelection = separateTurn(request)
                || sessionId.startsWith("ops_incident_") || session.getReviewIncidentRef() != null;
        // A selected resource belongs to a new turn, not the active run's mode or host scope.
        SteerTarget target = resourceSelection ? null : prepareDelivery(request, decision, userId);
        String requestJson = writeRequest(request);
        if (requestJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                > AiChatQueueService.MAX_REQUEST_BYTES) {
            throw new BusinessException(400, "插话消息过大");
        }
        // A queue fallback was explicitly sent while a run is active or waiting; wake it as
        // soon as the current run ends instead of waiting for the enqueue grace.
        Instant nextAttempt = Instant.now();
        long id = target != null && decision.canSteer() && !hasAttachments(request)
                ? queue.insertSteer(target, sourceIp, requestJson, nextAttempt)
                : queue.insert(sessionId, userId, sourceIp, requestJson, nextAttempt);
        return toVO(queue.find(id, userId).orElseThrow(() -> new BusinessException(409, "消息已变化")));
    }

    static boolean separateTurn(AiChatRequest request) {
        return request.getIncidentRef() != null || request.getConnectorId() != null
                || AssistantTools.requiresSeparateTurn(request.getMessage());
    }

    private SteerTarget prepareDelivery(AiChatRequest request, SessionDeliveryGate.Decision decision, long userId) {
        String sessionId = request.getSessionId();
        String runId = runs == null ? null : runs.activeRunId(sessionId);
        SteerTarget target = null;
        AiChatRuns.DeliverySettings settings = null;
        if (runId != null && decision.unfinishedRun()) {
            target = queue.activeSteerTarget(sessionId)
                    .filter(run -> runId.equals(run.runId()) && run.userId() == userId).orElse(null);
            if (target != null) {
                settings = runs.deliverySettings(sessionId, runId);
                if (!runId.equals(runs.activeRunId(sessionId))) {
                    target = null;
                    settings = null;
                }
            }
        } else if (runs != null && runId == null && !decision.unfinishedRun() && !decision.canSteer()) {
            settings = recentSettings(sessionId, userId);
        }
        completeFromRun(request, decision.session(), settings);
        return target;
    }

    private AiChatRuns.DeliverySettings recentSettings(String sessionId, long userId) {
        var source = runs.deliverySource(sessionId);
        if (source == null) return null;
        var latest = runs.latest(sessionId);
        return latest != null && latest.finalized() && source.runId().equals(latest.runId())
                && queue.wasRunActor(sessionId, source.runId(), userId) ? source.settings() : null;
    }

    /**
     * Phase A. The caller is the top-level orchestrator and already owns the run's
     * session mutation lease. A failed transaction rolls everything back so the rows
     * stay PENDING for the next model call.
     */
    @Transactional
    public List<SteerItem> claimPending(String sessionId) {
        return claimPending(sessionId, null).steers();
    }

    /**
     * Phase A with atomic pre-steer assistant sealing: when at least one valid pending steer
     * exists, seals the current assistant output BEFORE persisting the steer user row under the
     * same session lock and transaction.
     */
    @Transactional
    public ClaimResult claimPending(String sessionId,
                                    java.util.function.Supplier<OrchestrationRun.SegmentSnapshot> preSteerSegment) {
        return claimLocked(sessionId, false, preSteerSegment);
    }

    /** Advisory check used only to decide whether a plan-end model turn is needed. */
    public boolean hasPending(String sessionId) {
        var target = executingTarget(sessionId);
        return target != null && !queue.pendingSteers(target, false).isEmpty();
    }

    /**
     * Final no-tool turn: atomically close steer admission and claim whatever arrived
     * before CLOSING. After this transaction every new steer falls back to queue.
     */
    @Transactional
    public List<SteerItem> closeAndClaim(String sessionId) {
        return closeAndClaim(sessionId, null).steers();
    }

    @Transactional
    public ClaimResult closeAndClaim(String sessionId,
                                     java.util.function.Supplier<OrchestrationRun.SegmentSnapshot> preSteerSegment) {
        return claimLocked(sessionId, true, preSteerSegment);
    }

    // A late callback must not consume or close a successor, even for the same user.
    private SteerTarget executingTarget(String sessionId) {
        var execution = OrchestrationRun.current();
        if (execution == null || runs == null || sessionId == null || !sessionId.equals(execution.sessionId())
                || execution.runId() == null || !execution.runId().equals(runs.activeRunId(sessionId))) return null;
        return queue.activeSteerTarget(sessionId).filter(run -> execution.runId().equals(run.runId())).orElse(null);
    }

    private ClaimResult claimLocked(String sessionId, boolean close,
                                    java.util.function.Supplier<OrchestrationRun.SegmentSnapshot> preSteerSegment) {
        if (sessions.findByIdForUpdate(sessionId).isEmpty()) return new ClaimResult(null, List.of());
        var target = executingTarget(sessionId);
        if (target == null || (close && !runs.tryBeginClosing(sessionId))) return new ClaimResult(null, List.of());
        List<AiChatQueueRepository.Row> rows = queue.pendingSteers(target, true);
        record ValidSteer(AiChatQueueRepository.Row row, String text) { }
        List<ValidSteer> valid = new ArrayList<>();
        for (AiChatQueueRepository.Row row : rows) {
            String text;
            try {
                if (row.reportSteer()) {
                    text = queue.reportContext(row).orElse(null);
                } else {
                    var payload = json.readValue(row.requestJson(), AiChatRequest.class);
                    if (payload != null && separateTurn(payload)) {
                        // Recheck rows promoted under an earlier policy before sealing any history.
                        queue.deferSteer(row.id());
                        continue;
                    }
                    text = payload == null ? null : payload.getMessage();
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                text = null;
            } catch (BusinessException invalidReport) {
                queue.failSteer(row.id(), invalidReport.getMessage());
                continue;
            }
            if (text == null || text.isBlank()) {
                queue.failSteer(row.id(), "插话内容无效");
                continue;
            }
            valid.add(new ValidSteer(row, row.reportSteer() ? text : text.trim()));
        }
        if (valid.isEmpty()) return new ClaimResult(null, List.of());

        SealedAssistant sealed = null;
        if (preSteerSegment != null) {
            var snapshot = preSteerSegment.get();
            if (snapshot != null && snapshot.hasOutput()) {
                String processData = ChatMessageServerSegments.encodeProcessData(snapshot.segments());
                AiChatMessage assistant = writer.saveRunMessageWithTrustedResults(
                        sessionId, "assistant", snapshot.content() == null ? "" : snapshot.content(),
                        null, null, snapshot.trustedResults(), processData);
                if (chatEvidence != null) {
                    chatEvidence.bind(sessionId, target.runId(), assistant.getId(), true);
                }
                String createdAt = ChatTimestamps.toOffsetIso(assistant.getCreatedAt());
                sealed = new SealedAssistant(assistant.getId(), snapshot.content() == null ? "" : snapshot.content(),
                        snapshot.segments(), createdAt);
            }
        }

        List<SteerItem> items = new ArrayList<>(valid.size());
        for (ValidSteer entry : valid) {
            // The writer locks the same session row in this transaction and appends the
            // active message context. History keeps the original text.
            AiChatMessage message = writer.saveUserMessage(sessionId, entry.text(), List.of(), entry.row().userId(), null);
            if (queue.markSteerSending(entry.row().id()) == 1) {
                String createdAt = ChatTimestamps.toOffsetIso(message.getCreatedAt());
                items.add(new SteerItem(entry.row().id(), message.getId(), entry.text(), createdAt, entry.row().reportSteer()));
            }
        }
        return new ClaimResult(sealed, items);
    }

    /** Phase B: delete rows only after the model confirmed the turn. */
    @Transactional
    public List<SteerItem> confirmDelivered(List<SteerItem> items) {
        if (items == null || items.isEmpty()) return List.of();
        List<SteerItem> applied = new ArrayList<>();
        for (SteerItem item : items) {
            if (queue.deleteSteerSending(item.rowId()) == 1) applied.add(item);
        }
        return applied;
    }

    @Transactional
    public void completeRun(String sessionId, String status, boolean stoppedByUser) {
        if (sessionId == null) return;
        var execution = OrchestrationRun.current();
        finishRun(sessionId, execution == null ? null : execution.runId(), status, stoppedByUser);
    }

    /** Startup policy: PENDING becomes a failed queue retry; SENDING is history and stays failed. */
    @Transactional
    public void recoverSession(String sessionId) {
        if (sessions.findByIdForUpdate(sessionId).isEmpty()) return;
        queue.failSteerSending(sessionId, RESTART_SENDING_ERROR);
        if (queue.restrictSteersLocked(sessionId)) queue.steerPendingToQueuePending(sessionId);
        else queue.steerPendingToQueueFailed(sessionId, RESTART_PENDING_ERROR);
    }

    /** Run-end recovery must run before the queue wake listener and outside any run monitor. */
    @EventListener
    @Order(0)
    @Transactional
    public void onRunEnded(ChatRunEndedEvent event) {
        finishRun(event.sessionId(), event.runId(), event.status(), event.stoppedByUser());
    }

    private void finishRun(String sessionId, String runId, String status, boolean stoppedByUser) {
        if (sessions.findByIdForUpdate(sessionId).isEmpty()) return;
        // An end event can arrive after the successor has already admitted its own steers.
        String active = runs == null ? null : runs.activeRunId(sessionId);
        if (active != null && runId != null && !active.equals(runId)) return;
        queue.failSteerSending(sessionId, SENDING_ENDED_ERROR);
        boolean stopRequeue = stoppedByUser && !"FAILED".equals(status) && !"UNKNOWN".equals(status);
        boolean reportsOnly = queue.restrictSteersLocked(sessionId);
        if (reportsOnly || stopRequeue || "WAITING_INPUT".equals(status) || "COMPLETED".equals(status)) {
            queue.steerPendingToQueuePending(sessionId);
        } else {
            queue.steerPendingToQueueFailed(sessionId, PENDING_ENDED_ERROR);
        }
    }

    private void completeFromRun(AiChatRequest request, AiChatSession session,
                                 AiChatRuns.DeliverySettings settings) {
        if (request.getProvider() == null || request.getProvider().isBlank()) {
            request.setProvider(settings != null && settings.provider() != null
                    ? settings.provider() : session.getProvider());
        }
        if (settings != null) {
            if (request.getModel() == null || request.getModel().isBlank()) request.setModel(settings.model());
            if (request.getTargetAgentIds() == null) request.setTargetAgentIds(settings.targetAgentIds());
            if (request.getAgentKey() == null) request.setAgentKey(settings.agentKey());
            if (request.getEnableTools() == null) request.setEnableTools(settings.enableTools());
            // AiChatRequest defaults executionMode to BUILD, so a missing field is
            // indistinguishable from an explicit BUILD. The active run is authoritative.
            if (settings.executionMode() != null) {
                try {
                    request.setExecutionMode(ChatExecutionMode.valueOf(settings.executionMode()));
                } catch (IllegalArgumentException invalid) {
                    log.warn("Ignoring invalid active run execution mode");
                }
            }
        } else if (request.getExecutionMode() == null) {
            request.setExecutionMode(ChatExecutionMode.BUILD);
        }
        if (request.getResourceAgentId() == null) request.setResourceAgentId(session.getResourceAgentId());
        if (request.getWorkspaceClusterId() == null) request.setWorkspaceClusterId(session.getWorkspaceClusterId());
    }

    private boolean hasAttachments(AiChatRequest request) {
        return request.getAttachmentIds() != null && !request.getAttachmentIds().isEmpty();
    }

    private String writeRequest(AiChatRequest request) {
        try {
            return json.writeValueAsString(request);
        } catch (Exception invalid) {
            throw new BusinessException(400, "无法保存消息");
        }
    }

    private String readMessage(AiChatQueueRepository.Row row) {
        try {
            String message = json.readTree(row.requestJson()).path("message").asText("");
            return message.isBlank() ? null : message.trim();
        } catch (Exception invalid) {
            return null;
        }
    }

    private AiChatQueueItemVO toVO(AiChatQueueRepository.Row row) {
        return new AiChatQueueItemVO(row.id(), row.sessionId(), readMessage(row), row.state(),
                row.delivery(), row.attempts(), row.lastError(),
                row.createdAt() == null ? null : row.createdAt().toString());
    }
}
