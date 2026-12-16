package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.dto.AiChatSessionCreateRequest;
import com.easyshell.server.ai.model.entity.AiIterationMessage;
import com.easyshell.server.ai.model.vo.AiChatMessageVO;
import com.easyshell.server.ai.model.vo.AiChatResponseVO;
import com.easyshell.server.ai.model.vo.AiChatSessionVO;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.PlanConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSnapshotService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Task;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/chat")
public class AiChatController {

    private static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(20);

    private final AiChatService aiChatService;
    private final AiExecutionService aiExecutionService;
    private final PlanConfirmationManager planConfirmationManager;
    private final PlatformOperationConfirmationManager platformOperationConfirmationManager;
    private final AiIterationMessageRepository aiIterationMessageRepository;
    private final AiChatSubmissionService aiChatSubmissionService;
    private final AiChatSnapshotService aiChatSnapshotService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.service.AiChatContinuationService continuations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.service.ContinuationResumer continuationResumer;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.service.AiChatRuns chatRuns;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.context.ChatContextCompactionService contextCompaction;

    @org.springframework.beans.factory.annotation.Autowired
    public AiChatController(AiChatService aiChatService, AiExecutionService aiExecutionService,
                            PlanConfirmationManager planConfirmationManager,
                            PlatformOperationConfirmationManager platformOperationConfirmationManager,
                            AiIterationMessageRepository iterations, AiChatSubmissionService submissions,
                            AiChatSnapshotService aiChatSnapshotService) {
        this.aiChatService = aiChatService;
        this.aiExecutionService = aiExecutionService;
        this.planConfirmationManager = planConfirmationManager;
        this.platformOperationConfirmationManager = platformOperationConfirmationManager;
        this.aiIterationMessageRepository = iterations;
        this.aiChatSubmissionService = submissions;
        this.aiChatSnapshotService = aiChatSnapshotService;
    }

    public AiChatController(AiChatService aiChatService, AiExecutionService aiExecutionService,
                            PlanConfirmationManager planConfirmationManager,
                            PlatformOperationConfirmationManager platformOperationConfirmationManager,
                            AiIterationMessageRepository iterations, AiChatSubmissionService submissions) {
        this(aiChatService, aiExecutionService, planConfirmationManager, platformOperationConfirmationManager,
                iterations, submissions, null);
    }

    public AiChatController(AiChatService aiChatService, AiExecutionService aiExecutionService, PlanConfirmationManager planConfirmationManager,
                            AiIterationMessageRepository iterations, AiChatSubmissionService submissions) {
        this(aiChatService, aiExecutionService, planConfirmationManager,
                new PlatformOperationConfirmationManager(null), iterations, submissions, null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment = new org.springframework.core.env.StandardEnvironment();

    @PostMapping(value = "/stream", produces = {MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public ResponseEntity<?> chatStream(@RequestBody AiChatRequest request,
                                        Authentication auth,
                                        HttpServletRequest httpRequest) {
        // The mapping produces SSE; do not send this rejection through the generic
        // exception handler, which would try to serialize R with that preset type.
        if(environment.acceptsProfiles(org.springframework.core.env.Profiles.of("workspace-final"))) {
            return ResponseEntity.status(409).contentType(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.CACHE_CONTROL,"no-store")
                    .body(R.of(409,"USE_RUN_SUBMISSION",null));
        }
        Long userId = (Long) auth.getPrincipal();
        request.setInteractiveChat(httpRequest.getHeader("X-EasyShell-Relay") == null);
        Flux<ServerSentEvent<AgentEvent>> flux = withHeartbeats(
                aiChatService.chatStream(request, userId, httpRequest.getRemoteAddr()), HEARTBEAT_INTERVAL);
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header("X-Accel-Buffering", "no")
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .header(HttpHeaders.CONNECTION, "keep-alive")
                .body(flux);
    }

    static Flux<ServerSentEvent<AgentEvent>> withHeartbeats(Flux<AgentEvent> events, Duration interval) {
        return events.map(event -> ServerSentEvent.<AgentEvent>builder().data(event).build())
                .publish(shared -> Flux.merge(shared,
                        Flux.interval(interval)
                                .onBackpressureDrop()
                                .map(tick -> ServerSentEvent.<AgentEvent>builder().comment("heartbeat").build())
                                .takeUntilOther(shared.ignoreElements())));
    }

    @PostMapping("/runs")
    public R<AiChatSubmissionService.Result> startRun(
            @RequestBody AiChatRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication auth, HttpServletRequest httpRequest) {
        // A relay can opt out of personal interactions, never grant permissions by identifying itself.
        request.setInteractiveChat(httpRequest.getHeader("X-EasyShell-Relay") == null);
        return R.ok(aiChatSubmissionService.submit(request, (Long) auth.getPrincipal(), idempotencyKey,
                httpRequest.getRemoteAddr()));
    }

    @GetMapping("/runs/submission")
    public R<AiChatSubmissionService.Result> submission(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey, Authentication auth) {
        return R.ok(aiChatSubmissionService.lookup((Long) auth.getPrincipal(), idempotencyKey));
    }

    @PostMapping("/runs/submission/abandon")
    public R<AiChatSubmissionService.Result> abandonSubmission(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey, Authentication auth) {
        return R.ok(aiChatSubmissionService.abandon((Long) auth.getPrincipal(), idempotencyKey));
    }

    @PostMapping("/runs/submission/retire")
    public R<AiChatSubmissionService.Result> retireSubmission(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey, Authentication auth) {
        return R.ok(aiChatSubmissionService.retire((Long) auth.getPrincipal(), idempotencyKey));
    }

    @GetMapping("/runs/{runId}")
    public R<com.easyshell.server.ai.service.AiChatRuns.Snapshot> runSnapshot(
            @PathVariable String runId, Authentication auth) {
        return R.ok(aiChatService.runSnapshot(runId, (Long) auth.getPrincipal()));
    }

    @GetMapping("/sessions/{sessionId}/recovery")
    public R<AiChatService.RecoverySnapshot> recoverySnapshot(@PathVariable String sessionId,
                                                               @RequestParam(defaultValue = "100") int messageLimit,
                                                               Authentication auth) {
        return R.ok(aiChatService.recoverySnapshot(sessionId, (Long) auth.getPrincipal(), messageLimit));
    }

    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Flux<ServerSentEvent<com.fasterxml.jackson.databind.JsonNode>>> runEvents(
            @PathVariable String runId, @RequestParam(defaultValue = "0") long after,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId, Authentication auth) {
        long cursor = after;
        if (lastEventId != null && !lastEventId.isBlank()) {
            try { cursor = Long.parseLong(lastEventId); }
            catch (NumberFormatException invalid) { throw new BusinessException(400, "Invalid Last-Event-ID"); }
        }
        final long requestedCursor = cursor;
        // Defer cursor validation so an already-evicted cursor uses the same reset
        // contract as eviction that happens while the reader is connected.
        var events = Flux.defer(() -> aiChatService.runEvents(runId, (Long) auth.getPrincipal(), requestedCursor))
                // Keep the service-owned Jackson 2 tree. The Jackson 2 MVC converter is
                // registered before Jackson 3, so the SSE writer emits a raw JSON object
                // rather than re-quoting a String payload.
                .map(event -> ServerSentEvent.<com.fasterxml.jackson.databind.JsonNode>builder()
                        .id(Long.toString(event.sequence())).data(event.event()).build())
                .onErrorResume(BusinessException.class, error -> {
                    if (error.getCode() != 409) return Flux.error(error);
                    var reset = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                    reset.put("code", "EVENT_GAP");
                    reset.put("snapshotUrl", "/api/v1/ai/chat/runs/" + runId);
                    return Flux.just(ServerSentEvent.<com.fasterxml.jackson.databind.JsonNode>builder()
                            .event("reset").data(reset).build());
                });
        var heartbeat = events.publish(shared -> Flux.merge(shared,
                Flux.interval(HEARTBEAT_INTERVAL).onBackpressureDrop()
                        .map(tick -> ServerSentEvent.<com.fasterxml.jackson.databind.JsonNode>builder()
                                .comment("heartbeat").build())
                        .takeUntilOther(shared.ignoreElements())));
        return ResponseEntity.ok().header("X-Accel-Buffering", "no")
                .header(HttpHeaders.CACHE_CONTROL, "no-cache").body(heartbeat);
    }

    @PostMapping("/runs/{runId}/stop")
    public R<Void> stopRun(@PathVariable String runId, Authentication auth) {
        aiChatService.stopRun(runId, (Long) auth.getPrincipal());
        return R.ok();
    }

    /** Stop the active run before the client has received its runId (accepted stream). */
    @PostMapping("/sessions/{sessionId}/stop")
    public R<Void> stopSession(@PathVariable String sessionId, Authentication auth) {
        aiChatService.stopSessionRun(sessionId, (Long) auth.getPrincipal());
        return R.ok();
    }

    @GetMapping("/sessions")
    public R<List<AiChatSessionVO>> listSessions(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return R.ok(aiChatService.listSessions(userId));
    }

    /** Create an empty conversation shell for workflows that need a transcript first. */
    @PostMapping("/sessions")
    public R<AiChatSessionVO> createSession(
            @Valid @RequestBody(required = false) AiChatSessionCreateRequest request,
            Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return R.ok(aiChatService.createEmptySession(userId, request));
    }

    @PostMapping("/sessions/{sessionId}/steer")
    public R<com.easyshell.server.ai.model.vo.AiChatQueueItemVO> steer(
            @PathVariable String sessionId, @RequestBody AiChatRequest body,
            Authentication auth, HttpServletRequest httpRequest) {
        return R.ok(aiChatService.steer(sessionId, (Long) auth.getPrincipal(), body,
                httpRequest.getRemoteAddr()));
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public R<List<AiChatMessageVO>> getSessionMessages(@PathVariable String sessionId,
                                                         Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return R.ok(aiChatService.getSessionMessages(sessionId, userId));
    }

    /** Older-page cursor pagination for the UI; the legacy full-list endpoint stays intact. */
    @GetMapping("/sessions/{sessionId}/messages/page")
    public R<com.easyshell.server.ai.model.vo.AiChatMessagePageVO> getSessionMessagesPage(
            @PathVariable String sessionId,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(defaultValue = "50") int limit,
            Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return R.ok(aiChatService.getSessionMessagesPage(sessionId, beforeId, limit, userId));
    }

    /** Latest context checkpoint for a session; null when no compaction has run. */
    @GetMapping("/sessions/{sessionId}/compaction")
    public R<com.easyshell.server.ai.model.vo.AiChatCompactionVO> getCompaction(
            @PathVariable String sessionId, Authentication auth) {
        if (contextCompaction == null) {
            throw new BusinessException(503, "Context compaction is unavailable");
        }
        return R.ok(contextCompaction.latest(sessionId, (Long) auth.getPrincipal()));
    }

    @PatchMapping("/sessions/{sessionId}")
    public R<com.easyshell.server.ai.model.vo.AiChatSessionVO> updateSession(
            @PathVariable String sessionId,
            @Valid @RequestBody com.easyshell.server.ai.model.dto.AiChatSessionUpdateRequest request,
            Authentication auth, HttpServletRequest httpRequest) {
        Long userId = (Long) auth.getPrincipal();
        return R.ok(aiChatService.updateSession(sessionId, request, userId, httpRequest.getRemoteAddr()));
    }

    @DeleteMapping("/sessions/{sessionId}")
    public R<Void> deleteSession(@PathVariable String sessionId,
                                  Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        aiChatService.deleteSession(sessionId, userId);
        return R.ok();
    }

    @GetMapping("/pending-approvals")
    @PreAuthorize("hasRole('USER')")
    public R<List<Task>> getPendingApprovals(
            @RequestParam(defaultValue = "pending") String status, Authentication auth) {
        return R.ok("pending".equals(status)
                ? aiExecutionService.getPendingApprovals()
                : aiExecutionService.getApprovalHistory(status));
    }

    @GetMapping("/sessions/{sessionId}/approvals")
    @PreAuthorize("hasRole('USER')")
    public R<List<com.easyshell.server.ai.model.vo.PendingApprovalVO>> getSessionApprovals(
            @PathVariable String sessionId,
            @RequestParam(defaultValue = "false") boolean includeDescendants, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        aiChatService.requireSessionOwner(sessionId, userId);
        return R.ok(includeDescendants ? aiChatSnapshotService.pendingApprovals(sessionId, userId)
                : aiExecutionService.getPendingApprovalsForSession(sessionId));
    }

    /** One polling projection for the chat page: approvals, questions and personal work state. */
    @GetMapping("/sessions/{sessionId}/snapshot")
    @PreAuthorize("hasRole('USER')")
    public R<AiChatSnapshotService.Snapshot> getSessionSnapshot(
            @PathVariable String sessionId, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        aiChatService.requireSessionOwner(sessionId, userId);
        return R.ok(aiChatSnapshotService.snapshot(sessionId, userId));
    }

    @PostMapping("/approve/{taskId}")
    @PreAuthorize("hasRole('USER')")
    public R<java.util.Map<String, Object>> approveExecution(@PathVariable String taskId,
                                     @RequestBody(required = false) ApprovalDecisionRequest body,
                                     Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        // Older pages also posted the empty manual request from their account-wide automatic timer.
        if (body == null || body.decision() == null) throw new BusinessException(409, "EXPLICIT_APPROVAL_REQUIRED");
        aiExecutionService.approveExecution(taskId, userId, body.decision());
        return R.ok(riskDecision(taskId));
    }

    public record ApprovalDecisionRequest(com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision decision) {}

    @PostMapping("/reject/{taskId}")
    @PreAuthorize("hasRole('USER')")
    public R<java.util.Map<String, Object>> rejectExecution(@PathVariable String taskId,
                                     Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        aiExecutionService.rejectExecution(taskId, userId);
        return R.ok(riskDecision(taskId));
    }

    private java.util.Map<String, Object> riskDecision(String taskId) {
        var row = continuations == null ? null : continuations.findByWaitRef(taskId);
        boolean suspended = row != null && "RISK_CONFIRMATION".equals(row.waitKind())
                && !"WAITING".equals(row.state());
        if (!suspended) return java.util.Map.of("suspended", false);
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("suspended", true);
        if (row.suspendedRunId() != null && !row.suspendedRunId().isBlank()) {
            payload.put("suspendedRunId", row.suspendedRunId());
        }
        String resumedRunId = row.successorRunId();
        if (resumedRunId != null && !resumedRunId.equals(row.suspendedRunId())) {
            payload.put("resumedRunId", resumedRunId);
        }
        return payload;
    }

    @PostMapping("/sessions/{sessionId}/process-data")
    public R<Void> saveProcessData(@PathVariable String sessionId,
                                    @RequestBody java.util.Map<String, String> body,
                                    Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        aiChatService.saveProcessData(sessionId, userId, body.get("processData"));
        return R.ok();
    }

    @PostMapping("/sessions/{sessionId}/plan/confirm")
    public R<java.util.Map<String, Object>> confirmPlan(@PathVariable String sessionId, @RequestBody(required = false) PlanDecisionRequest body, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        aiChatService.requireSessionRunnable(sessionId, userId);
        requirePlanId(body);
        if (planConfirmationManager.confirm(sessionId, body.planId(), userId)) {
            return R.ok(java.util.Map.of("suspended", false));
        }
        var ready = continuations == null ? null : continuations.decidePlan(sessionId, body.planId(), userId, true);
        if (ready == null) throw new BusinessException(409, "Plan is no longer awaiting confirmation");
        String runId = continuationResumer == null ? null : continuationResumer.tryResume(ready.id());
        return R.ok(java.util.Map.of("suspended", true, "resumedRunId", runId == null ? "" : runId));
    }

    @PostMapping("/sessions/{sessionId}/plan/reject")
    public R<java.util.Map<String, Object>> rejectPlan(@PathVariable String sessionId, @RequestBody(required = false) PlanDecisionRequest body, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        aiChatService.requireSessionRunnable(sessionId, userId);
        requirePlanId(body);
        if (planConfirmationManager.reject(sessionId, body.planId(), userId)) {
            return R.ok(java.util.Map.of("suspended", false));
        }
        var ready = continuations == null ? null : continuations.decidePlan(sessionId, body.planId(), userId, false);
        if (ready == null) throw new BusinessException(409, "Plan is no longer awaiting confirmation");
        String runId = continuationResumer == null ? null : continuationResumer.tryResume(ready.id());
        return R.ok(java.util.Map.of("suspended", true, "resumedRunId", runId == null ? "" : runId));
    }

    public record PlanDecisionRequest(String planId) {}

    @PostMapping("/sessions/{sessionId}/platform-operations/{operationId}/confirm")
    public R<Void> confirmPlatformOperation(@PathVariable String sessionId, @PathVariable String operationId, Authentication auth, HttpServletRequest request) {
        Long actor = (Long) auth.getPrincipal();
        aiChatService.requireSessionRunnable(sessionId, actor);
        if (!platformOperationConfirmationManager.decide(operationId, sessionId, actor, true, request.getRemoteAddr()))
            throw new BusinessException(409, "PLATFORM_OPERATION_NOT_PENDING", "Platform operation is no longer awaiting confirmation");
        return R.ok();
    }

    @PostMapping("/sessions/{sessionId}/platform-operations/{operationId}/reject")
    public R<Void> rejectPlatformOperation(@PathVariable String sessionId, @PathVariable String operationId, Authentication auth, HttpServletRequest request) {
        Long actor = (Long) auth.getPrincipal();
        aiChatService.requireSessionRunnable(sessionId, actor);
        if (!platformOperationConfirmationManager.decide(operationId, sessionId, actor, false, request.getRemoteAddr()))
            throw new BusinessException(409, "PLATFORM_OPERATION_NOT_PENDING", "Platform operation is no longer awaiting confirmation");
        return R.ok();
    }

    private void requirePlanId(PlanDecisionRequest body) {
        if (body == null || body.planId() == null || body.planId().isBlank()) {
            throw new BusinessException(400, "planId is required");
        }
    }

    @PostMapping("/sessions/{sessionId}/checkpoint/{stepIndex}/approve")
    public R<Void> approveCheckpoint(@PathVariable String sessionId,
                                      @PathVariable int stepIndex,
                                      Authentication auth) {
        aiChatService.requireSessionRunnable(sessionId, (Long) auth.getPrincipal());
        planConfirmationManager.confirmStepCheckpoint(sessionId, stepIndex, (Long) auth.getPrincipal());
        return R.ok();
    }

    @PostMapping("/sessions/{sessionId}/checkpoint/{stepIndex}/reject")
    public R<Void> rejectCheckpoint(@PathVariable String sessionId,
                                     @PathVariable int stepIndex,
                                     Authentication auth) {
        aiChatService.requireSessionRunnable(sessionId, (Long) auth.getPrincipal());
        planConfirmationManager.rejectStepCheckpoint(sessionId, stepIndex, (Long) auth.getPrincipal());
        return R.ok();
    }

    @GetMapping("/sessions/{sessionId}/trace")
    public R<List<AiIterationMessage>> getSessionTrace(@PathVariable String sessionId,
                                                        Authentication auth) {
        aiChatService.requireSessionOwner(sessionId, (Long) auth.getPrincipal());
        return R.ok(aiIterationMessageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId));
    }
}
