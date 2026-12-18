package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.dto.AiSecurityScanPolicy;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionRecovery;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Freeze scheduled targets before registering the investigation with the chat service.
 */
@Slf4j
@Service
public class AiSecurityScanScheduleService {
    private static final List<HostSecurityScanStatus> ACTIVE_SCAN_STATUSES =
            List.of(HostSecurityScanStatus.PENDING, HostSecurityScanStatus.RUNNING,
                    HostSecurityScanStatus.WAITING);

    private final AiScheduledTaskRepository scheduledTasks;
    private final AiScheduleOccurrenceService occurrences;
    private final ScheduledTargetResolver targetResolver;
    private final HostIdentityService identities;
    private final HostSecurityScanService scans;
    private final HostSecurityScanAdmissionRecovery recovery;
    private final HostSecurityScanRepository scanRepository;
    private final AiChatSessionRepository sessions;
    private final AiSessionWorkspaceService workspaces;
    private final AiChatService chatService;
    private final LiteUserAccess users;
    private final AuditLogService audit;
    private final SensitiveDataFilter sensitiveDataFilter;
    private final ObjectMapper json;
    private AgentRepository agents;

    @Autowired(required = false)
    public void setAgents(AgentRepository agents) {
        this.agents = agents;
    }

    public AiSecurityScanScheduleService(AiScheduledTaskRepository scheduledTasks,
                                         AiScheduleOccurrenceService occurrences,
                                         ScheduledTargetResolver targetResolver,
                                         HostIdentityService identities,
                                         HostSecurityScanService scans,
                                         HostSecurityScanAdmissionRecovery recovery,
                                         HostSecurityScanRepository scanRepository,
                                         AiChatSessionRepository sessions,
                                         AiSessionWorkspaceService workspaces,
                                         @Lazy AiChatService chatService,
                                         LiteUserAccess users,
                                         AuditLogService audit,
                                         SensitiveDataFilter sensitiveDataFilter,
                                         ObjectMapper json) {
        this.scheduledTasks = scheduledTasks;
        this.occurrences = occurrences;
        this.targetResolver = targetResolver;
        this.identities = identities;
        this.scans = scans;
        this.recovery = recovery;
        this.scanRepository = scanRepository;
        this.sessions = sessions;
        this.workspaces = workspaces;
        this.chatService = chatService;
        this.users = users;
        this.audit = audit;
        this.sensitiveDataFilter = sensitiveDataFilter;
        this.json = json;
    }

    public record ManualRun(Long actor, String occurrenceKey) {}

    /** Reject a racing edit synchronously. Release the lock before target discovery and scan admission. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ManualRun prepareManual(long id, int expectedVersion, Long actor, String requestKey) {
        AiScheduledTask task = scheduledTasks.lockById(id)
                .orElseThrow(() -> new BusinessException(404, "NOT_FOUND"));
        AiSchedulerService.requireCreator(task, actor);
        if (!task.isSecurityScan() || expectedVersion < 1 || !Objects.equals(expectedVersion, task.getDefinitionVersion())) {
            throw new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED");
        }
        AiSchedulerService.requireCreatorReviewComplete(task);
        ScheduledScriptCron.calendar(task);
        return new ManualRun(actor, SecurityScanPlanKey.manual(id, actor, expectedVersion, requestKey));
    }

    public void execute(AiScheduledTask task, Instant planTime, ManualRun manual) {
        var trigger = manual == null ? ScheduleTrigger.TIMER : ScheduleTrigger.manual(manual.actor());
        boolean manualRun = trigger.manual();
        Long triggerActor = trigger.requestedBy();
        if (manualRun) AiSchedulerService.requireCreator(task, triggerActor);
        int version = SecurityScanPlanKey.definitionVersion(task);
        String occurrenceKey = manualRun ? manual.occurrenceKey() : SecurityScanPlanKey.scheduled(task, planTime, version);
        AiSecurityScanPolicy policy = parsePolicy(task);
        TargetResolution resolution = resolveTargets(task);
        List<Map<String, Object>> targetSnapshots = buildTargetSnapshots(resolution);
        String definitionJson = definitionSnapshot(task, policy, planTime, occurrenceKey, version,
                trigger, targetSnapshots);
        String targetJson = targetSnapshot(task, resolution, targetSnapshots);

        String occurrenceId = occurrences.claimSecurity(task.getId(), occurrenceKey, planTime,
                version, definitionJson, targetJson, trigger);
        if (occurrenceId == null) {
            log.info("Security occurrence already claimed task={} key={}", task.getId(), occurrenceKey);
            return;
        }

        Long actorId = task.executionActor();
        if (actorId == null || actorId <= 0) {
            skip(task, occurrenceId, "EXECUTION_ACCOUNT_NOT_BOUND", manualRun, triggerActor);
            return;
        }
        String actorName;
        try {
            actorName = users.requireActive(actorId).getUsername();
        } catch (RuntimeException disabled) {
            skip(task, occurrenceId, "EXECUTION_ACCOUNT_DISABLED", manualRun, triggerActor);
            return;
        }
        if (policy == null) {
            skip(task, occurrenceId, "INVALID_SECURITY_POLICY", manualRun, triggerActor);
            return;
        }
        if (!resolution.complete()) {
            skip(task, occurrenceId, resolution.reason(), manualRun, triggerActor);
            return;
        }

        var active = scanRepository.findFirstByScheduledTaskIdAndStatusInOrderByIdDesc(
                task.getId(), ACTIVE_SCAN_STATUSES);
        if (active.isPresent()) {
            overlap(task, occurrenceId, active.get().getId(), manualRun, triggerActor);
            return;
        }

        String sessionId;
        try {
            sessionId = ensureSession(task, actorId, policy, occurrenceId);
        } catch (RuntimeException failure) {
            fail(task, occurrenceId, "CHAT_SESSION_FAILED", manualRun, triggerActor);
            return;
        }

        Map<String, Object> requestSnapshot = new LinkedHashMap<>();
        requestSnapshot.put("schemaVersion", 1);
        requestSnapshot.put("objective", policy.objective());
        requestSnapshot.put("scope", policy.scope());
        requestSnapshot.put("targetAgentIds", resolution.activeAgentIds());

        HostSecurityScanService.ScheduledAdmission admission;
        try {
            var schedule = new HostSecurityScanAdmissionWriter.ScheduleRef(task.getId(), version, manualRun);
            admission = scans.admitScheduled(actorId, actorName, sessionId, schedule,
                    occurrenceId, occurrenceKey, json(requestSnapshot), definitionJson,
                    resolution.targetGenerations(), "scheduler");
        } catch (BusinessException conflict) {
            if ("SCHEDULE_DEFINITION_CHANGED".equals(conflict.getErrorCode())) {
                skip(task, occurrenceId, conflict.getErrorCode(), manualRun, triggerActor);
            } else if (conflict.getCode() == 409) {
                Long original = scanRepository.findFirstByScheduledTaskIdAndStatusInOrderByIdDesc(
                        task.getId(), ACTIVE_SCAN_STATUSES).map(HostSecurityScan::getId).orElse(null);
                overlap(task, occurrenceId, original, manualRun, triggerActor);
            } else {
                fail(task, occurrenceId, "SCAN_ADMISSION_FAILED: " + conflict.getMessage(),
                        manualRun, triggerActor);
            }
            return;
        }
        HostSecurityScan scan = admission.scan();
        if (!admission.created()) {
            overlap(task, occurrenceId, scan.getId(), manualRun, triggerActor);
            return;
        }

        var schedule = new ChatLaunch.Schedule(task.getId(), occurrenceId, version, trigger);
        var start = new ChatLaunch.Investigation(scan.getId(), actorId, sessionId, null, schedule);
        AiChatRequest chat = new AiChatRequest();
        chat.setSessionId(sessionId);
        String conclusionInstruction = policy.executionMode() == com.easyshell.server.ai.context.ChatExecutionMode.PLAN
                ? "PLAN 是只读评估。不要执行主机检查或修改风险记录；调用 summarizeSecurityInvestigation 保存评估结论，区分已读资料与尚未验证的主机范围。"
                : HostSecurityScanService.SUMMARY_INSTRUCTION;
        chat.setMessage(policy.message() + "\n\n" + conclusionInstruction);
        chat.setTargetAgentIds(resolution.activeAgentIds());
        chat.setProvider(policy.provider());
        chat.setModel(policy.model());
        chat.setReasoningEffort(policy.reasoningEffort());
        chat.setExecutionMode(policy.executionMode());
        chat.setEnableTools(true);

        try {
            var expected = new LinkedHashMap<String, Long>();
            resolution.targetGenerations().forEach(host -> expected.put(host.agentId(), host.generation()));
            var run = chatService.startInvestigationRun(chat, start, "scheduler", (runId, registeredSession) -> {
                scans.bindInitialRun(scan.getId(), actorId, registeredSession, runId, "scheduler", expected);
                occurrences.bindScan(start, occurrenceKey, definitionJson, runId);
            });
            try {
                task.setLastRunAt(StorageTime.now());
                scheduledTasks.updateLastRunAt(task.getId(), task.getLastRunAt());
            } catch (RuntimeException bookkeeping) {
                log.warn("Security schedule lastRunAt failed task={} class={}",
                        task.getId(), bookkeeping.getClass().getSimpleName());
            }
            try {
                audit.log(actorId, actorName, "SECURITY_SCAN_SCHEDULE_EXECUTE", "ai_scheduled_task",
                        String.valueOf(task.getId()), "occurrence=" + occurrenceId + ", scan=" + scan.getId()
                                + ", run=" + run.runId() + ", definitionVersion=" + version
                                + ", source=" + (manualRun ? "manual" : "scheduler"),
                        manualRun ? null : "scheduler", "success");
            } catch (RuntimeException auditFailure) {
                log.warn("Security schedule start audit failed task={} class={}",
                        task.getId(), auditFailure.getClass().getSimpleName());
            }
        } catch (RuntimeException failure) {
            if (recovery.retireUnstarted(start)) {
                auditSkip(task, occurrenceId, "FAILED", "AI_RUN_START_FAILED", manualRun, triggerActor);
            } else {
                log.warn("Security schedule start not acknowledged scan={} class={}",
                        scan.getId(), failure.getClass().getSimpleName());
            }
        }
    }

    private AiSecurityScanPolicy parsePolicy(AiScheduledTask task) {
        try {
            return AiSecurityScanPolicy.parse(json, task.getSecurityPolicyJson());
        } catch (BusinessException invalid) {
            log.warn("Security policy invalid task={} reason={}", task.getId(), invalid.getMessage());
            return null;
        }
    }

    private TargetResolution resolveTargets(AiScheduledTask task) {
        List<String> resolved;
        try {
            resolved = targetResolver.resolve(task);
        } catch (RuntimeException invalid) {
            return new TargetResolution(List.of(), List.of(), List.of(), List.of(), "TARGET_RESOLUTION_FAILED");
        }
        TreeSet<String> unique = new TreeSet<>();
        for (String agentId : resolved) if (agentId != null && !agentId.isBlank()) unique.add(agentId.trim());
        if (unique.size() > 50) {
            return new TargetResolution(List.copyOf(unique), List.of(), List.of(), List.of(),
                    "TARGET_LIMIT_EXCEEDED");
        }
        List<String> agentIds = List.copyOf(unique);
        Map<String, Long> generations = agentIds.isEmpty() ? Map.of() : identities.activeGenerations(agentIds);
        List<String> active = new ArrayList<>();
        List<HostSecurityScanAdmissionWriter.TargetGeneration> frozen = new ArrayList<>();
        List<String> inactive = new ArrayList<>();
        for (String agentId : agentIds) {
            Long generation = generations.get(agentId);
            if (generation == null) {
                inactive.add(agentId);
            } else {
                active.add(agentId);
                frozen.add(new HostSecurityScanAdmissionWriter.TargetGeneration(agentId, generation));
            }
        }
        String reason = unique.isEmpty() ? "NO_TARGET_HOSTS"
                : inactive.isEmpty() ? null : "TARGET_NOT_ACTIVE: " + String.join(",", inactive);
        return new TargetResolution(agentIds, List.copyOf(active), List.copyOf(frozen),
                inactive, reason);
    }

    private String ensureSession(AiScheduledTask task, Long actorId, AiSecurityScanPolicy policy,
                                 String occurrenceId) {
        // A late run event from a prior occurrence must not close a new investigation.
        String sessionId = "scan_" + occurrenceId;
        var existing = sessions.findById(sessionId);
        if (existing.isPresent()) {
            if (!actorId.equals(existing.get().getUserId())) {
                throw new BusinessException(409, "Security scan session owner changed");
            }
            return sessionId;
        }
        AiChatSession session = new AiChatSession();
        session.setId(sessionId);
        session.setUserId(actorId);
        session.setTitle(bounded("安全扫描: " + task.getName(), 128));
        session.setProvider(policy.provider() == null ? "default" : policy.provider());
        session.setMessageCount(0);
        try {
            workspaces.initializeRoot(session, null, actorId);
            sessions.saveAndFlush(session);
            return sessionId;
        } catch (RuntimeException failure) {
            var winner = sessions.findById(sessionId);
            if (winner.isPresent()) {
                if (!actorId.equals(winner.get().getUserId())) {
                    throw new BusinessException(409, "Security scan session owner changed");
                }
                return sessionId;
            }
            throw failure;
        }
    }

    private String definitionSnapshot(AiScheduledTask task, AiSecurityScanPolicy policy,
                                      Instant planTime, String occurrenceKey, int version,
                                      ScheduleTrigger trigger, List<Map<String, Object>> targetSnapshots) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("schemaVersion", 2);
        snapshot.put("scanType", "SCHEDULED");
        snapshot.put("toolPolicy", "HOST_SECURITY_H3");
        snapshot.put("requiresAiSummary", true);
        snapshot.put("scheduledTaskId", task.getId());
        snapshot.put("definitionVersion", version);
        snapshot.put("occurrenceKey", occurrenceKey);
        snapshot.put("scheduledFor", planTime.toString());
        snapshot.put("manual", trigger.manual());
        snapshot.put("trigger", trigger);
        snapshot.put("cronExpression", task.getCronExpression());
        snapshot.put("timeZone", ScheduledScriptCron.storedZone(task));
        snapshot.put("calendar", ScheduledScriptCron.snapshot(task, planTime));
        snapshot.put("targetType", task.getTargetType());
        snapshot.put("targetIds", task.getTargetIds());
        snapshot.put("targets", targetSnapshots);
        snapshot.put("executionActor", task.executionActor());
        if (policy != null) {
            snapshot.put("securityPolicy", policy.snapshot());
        } else {
            snapshot.put("securityPolicyInvalid", true);
            snapshot.put("securityPolicyRaw", bounded(task.getSecurityPolicyJson(), 60_000));
        }
        return json(snapshot);
    }

    private String targetSnapshot(AiScheduledTask task, TargetResolution resolution,
                                  List<Map<String, Object>> targetSnapshots) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("schemaVersion", 1);
        snapshot.put("targetType", task.getTargetType());
        snapshot.put("requestedAgentIds", resolution.requestedAgentIds());
        snapshot.put("targets", targetSnapshots);
        snapshot.put("inactiveAgentIds", resolution.inactiveAgentIds());
        snapshot.put("resolvedAt", Instant.now().toString());
        return json(snapshot);
    }

    private List<Map<String, Object>> buildTargetSnapshots(TargetResolution resolution) {
        if (resolution.targetGenerations().isEmpty()) return List.of();
        Map<String, Agent> agentMap = new HashMap<>();
        if (agents != null) {
            Iterable<Agent> found = agents.findAllById(resolution.activeAgentIds());
            if (found != null) {
                for (Agent agent : found) {
                    if (agent != null && agent.getId() != null) agentMap.put(agent.getId(), agent);
                }
            }
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (HostSecurityScanAdmissionWriter.TargetGeneration target : resolution.targetGenerations()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("agentId", target.agentId());
            item.put("generation", target.generation());
            Agent agent = agentMap.get(target.agentId());
            if (agent != null) {
                if (agent.getHostname() != null && !agent.getHostname().isBlank()) {
                    item.put("hostname", agent.getHostname().trim());
                }
                String ip = HostSecurityScanService.effectiveIp(agent);
                if (ip != null) item.put("ip", ip);
            }
            result.add(item);
        }
        return List.copyOf(result);
    }

    private void overlap(AiScheduledTask task, String occurrenceId, Long originalScanId,
                         boolean manualRun, Long triggerActor) {
        String reason = originalScanId == null
                ? "Another scan of this plan is PENDING/RUNNING/WAITING"
                : "Another scan of this plan is PENDING/RUNNING/WAITING (scan " + originalScanId + ")";
        occurrences.skippedOverlap(occurrenceId, reason, originalScanId);
        auditSkip(task, occurrenceId, "SKIPPED_OVERLAP", reason, manualRun, triggerActor);
    }

    private void skip(AiScheduledTask task, String occurrenceId, String reason,
                      boolean manualRun, Long triggerActor) {
        occurrences.skipped(occurrenceId, reason);
        auditSkip(task, occurrenceId, "SKIPPED", reason, manualRun, triggerActor);
    }

    private void fail(AiScheduledTask task, String occurrenceId, String reason,
                      boolean manualRun, Long triggerActor) {
        String safeReason = sensitiveDataFilter.filter(reason);
        occurrences.failScanClaim(occurrenceId, safeReason);
        auditSkip(task, occurrenceId, "FAILED", safeReason, manualRun, triggerActor);
    }

    private void auditSkip(AiScheduledTask task, String occurrenceId, String result, String reason,
                           boolean manualRun, Long triggerActor) {
        Long actor = manualRun && triggerActor != null ? triggerActor : task.executionActor();
        String name = "account:" + actor;
        try { name = users.requireActive(actor).getUsername(); } catch (RuntimeException ignored) { }
        try {
            audit.log(actor, name, "SECURITY_SCAN_SCHEDULE_SKIPPED", "ai_scheduled_task",
                    String.valueOf(task.getId()), "occurrence=" + occurrenceId + ", result=" + result
                            + ", reason=" + bounded(reason, 500)
                            + ", source=" + (manualRun ? "manual" : "scheduler"),
                    manualRun ? null : "scheduler", "failure");
        } catch (RuntimeException auditFailure) {
            log.warn("Security schedule skip audit failed task={} class={}",
                    task.getId(), auditFailure.getClass().getSimpleName());
        }
    }

    private String json(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot serialize security schedule snapshot", failure);
        }
    }

    private static String bounded(String value, int max) {
        if (value == null) return null;
        return value.substring(0, Math.min(max, value.length()));
    }

    private record TargetResolution(List<String> requestedAgentIds, List<String> activeAgentIds,
                                    List<HostSecurityScanAdmissionWriter.TargetGeneration> targetGenerations,
                                    List<String> inactiveAgentIds, String reason) {
        boolean complete() {
            return reason == null && !targetGenerations.isEmpty();
        }
    }
}
