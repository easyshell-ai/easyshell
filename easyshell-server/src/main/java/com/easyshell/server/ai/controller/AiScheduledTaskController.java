package com.easyshell.server.ai.controller;

import com.easyshell.server.security.AuditUsers;
import com.easyshell.server.ai.model.dto.AiModelSelection;
import com.easyshell.server.ai.model.dto.AiScheduledTaskRequest;
import com.easyshell.server.ai.model.dto.AiSecurityScanPolicy;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.model.vo.AiScheduledTaskVO;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiSchedulerService;
import com.easyshell.server.common.time.ScheduleCalendar;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.ai.service.ScheduledScriptCron;
import com.easyshell.server.ai.service.ScheduledScriptIntent;
import com.easyshell.server.ai.service.ScheduledConfirmationTracker;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/v1/ai/scheduled-tasks")
@RequiredArgsConstructor
public class AiScheduledTaskController {

    private final AiScheduledTaskRepository taskRepository;
    private final AiSchedulerService schedulerService;
    private final AiScheduleOccurrenceService occurrences;
    private final AuditLogService auditLogService;
    private final ObjectMapper json;
    private final com.easyshell.server.security.LiteUserAccess users;
    private final ScheduledConfirmationTracker confirmations;

    @GetMapping("/time-zones")
    @PreAuthorize("hasRole('USER')")
    public R<List<String>> timeZones() {
        return R.ok(ScheduleCalendar.regions());
    }

    @GetMapping("/preview")
    @PreAuthorize("hasRole('USER')")
    public R<List<ScheduleCalendar.Moment>> preview(@RequestParam String cronExpression,
                                                    @RequestParam String timeZone,
                                                    @RequestParam(defaultValue = "FIRST") ScheduleCalendar.Overlap overlapPolicy) {
        return R.ok(ScheduleCalendar.parse(cronExpression, timeZone, overlapPolicy).preview(Instant.now()));
    }

    @GetMapping
    @PreAuthorize("hasRole('USER')")
    public R<List<AiScheduledTaskVO>> list(Authentication auth) {
        requireUserId(auth);
        List<AiScheduledTask> tasks = taskRepository.findAllByOrderByCreatedAtDesc();
        List<AiScheduledTaskVO> vos = tasks.stream().map(this::toVO).collect(Collectors.toList());
        return R.ok(vos);
    }

    @GetMapping("/{id}/occurrences")
    @PreAuthorize("hasRole('USER')")
    public R<List<AiScheduleOccurrenceService.Occurrence>> occurrences(@PathVariable Long id,
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            @RequestParam(required = false) Long scanId, @RequestParam(required = false) Long reportId) {
        requireTask(id);
        if (scanId == null && reportId == null) return R.ok(occurrences.list(id, limit));
        if ((scanId != null && reportId != null) || (scanId != null ? scanId : reportId) <= 0) {
            throw new BusinessException(400, "SCHEDULE_OCCURRENCE_FILTER_INVALID");
        }
        return R.ok(occurrences.list(id, 1, scanId, reportId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<AiScheduledTaskVO> getById(@PathVariable Long id, Authentication auth, HttpServletRequest httpRequest) {
        AiScheduledTask task = requireAccess(id, auth);
        return R.ok(toVO(task));
    }

    @PostMapping
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<AiScheduledTaskVO> create(@Valid @RequestBody AiScheduledTaskRequest request,
                                       Authentication auth, HttpServletRequest httpRequest) {
        Long userId = requireUserId(auth);
        requireCreatorAsExecutor(request, userId);
        String cronExpression = AiSchedulerService.normalizeCronExpression(request.getCronExpression());

        AiScheduledTask task = new AiScheduledTask();
        task.setName(request.getName());
        task.setDescription(request.getDescription());
        task.setTaskType(request.getTaskType());
        task.setCronExpression(cronExpression);
        task.setTargetType(request.getTargetType());
        task.setTargetIds(request.getTargetIds());
        task.setScriptTemplate(request.getScriptTemplate());
        task.setAiPrompt(request.getAiPrompt());
        applyAiSettings(task, request);
        task.setEnabled(request.getEnabled() != null ? request.getEnabled() : true);
        task.setNotifyStrategy(request.getNotifyStrategy());
        task.setNotifyChannels(request.getNotifyChannels());
        task.setNotifyAiPrompt(request.getNotifyAiPrompt());
        applyCalendar(task, request, true);
        task.setDefinitionVersion(1);
        task.setCreatedBy(userId);
        task.setExecutionUserId(userId);
        ScheduledScriptCron.reset(task, Instant.now());

        task = taskRepository.save(task);

        if (task.isSecurityScan() && task.getEnabled()) {
            scheduleAfterCommit(task);
        }

        auditLogService.logSync(userId, AuditUsers.name(auth), "CREATE_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(task.getId()), "创建定时任务: " + task.getName(),
                httpRequest.getRemoteAddr(), "success");

        return R.ok(toVO(task));
    }

    @PutMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<AiScheduledTaskVO> update(@PathVariable Long id,
                                       @Valid @RequestBody AiScheduledTaskRequest request,
                                       Authentication auth, HttpServletRequest httpRequest) {
        Long userId = requireUserId(auth);
        AiScheduledTask task = lockOwned(id, userId);
        requireDefinitionVersion(task, request.getDefinitionVersion());
        requireCreatorAsExecutor(request, userId);
        String cronExpression = AiSchedulerService.normalizeCronExpression(request.getCronExpression());

        task.setExecutionUserId(userId);
        task.setName(request.getName());
        task.setDescription(request.getDescription());
        task.setTaskType(request.getTaskType());
        task.setCronExpression(cronExpression);
        task.setTargetType(request.getTargetType());
        task.setTargetIds(request.getTargetIds());
        task.setScriptTemplate(request.getScriptTemplate());
        task.setAiPrompt(request.getAiPrompt());
        applyAiSettings(task, request);
        task.setNotifyStrategy(request.getNotifyStrategy());
        task.setNotifyChannels(request.getNotifyChannels());
        task.setNotifyAiPrompt(request.getNotifyAiPrompt());
        applyCalendar(task, request, false);
        advanceVersion(task);
        if (request.getEnabled() != null) {
            task.setEnabled(request.getEnabled());
        }

        ScheduledScriptCron.reset(task, Instant.now());
        task = taskRepository.save(task);

        afterCommit(() -> confirmations.reconcileDefinition(id));
        if (task.isSecurityScan() && Boolean.TRUE.equals(task.getEnabled())) scheduleAfterCommit(task);
        else afterCommit(() -> schedulerService.cancelTask(id));

        auditLogService.logSync(userId, AuditUsers.name(auth), "UPDATE_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(task.getId()), "更新定时任务: " + task.getName(),
                httpRequest.getRemoteAddr(), "success");

        return R.ok(toVO(task));
    }

    @DeleteMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<Void> delete(@PathVariable Long id, Authentication auth, HttpServletRequest httpRequest) {
        Long userId = requireUserId(auth);

        AiScheduledTask task = lockTask(id);

        taskRepository.deleteById(id);
        afterCommit(() -> confirmations.reconcileDefinition(id));
        afterCommit(() -> schedulerService.cancelTask(id));

        auditLogService.logSync(userId, AuditUsers.name(auth), "DELETE_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(id), "删除定时任务: " + task.getName(),
                httpRequest.getRemoteAddr(), "success");

        return R.ok();
    }

    @PostMapping("/{id}/enable")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<Void> enable(@PathVariable Long id, Authentication auth, HttpServletRequest httpRequest) {
        Long userId = requireUserId(auth);
        AiScheduledTask task = lockOwned(id, userId);
        AiSchedulerService.requireCreatorReviewComplete(task);
        toggle(task, true);
        taskRepository.save(task);
        afterCommit(() -> confirmations.reconcileDefinition(id));
        if (task.isSecurityScan()) scheduleAfterCommit(task);
        auditLogService.logSync(userId, AuditUsers.name(auth), "ENABLE_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(id), null, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @PostMapping("/{id}/disable")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<Void> disable(@PathVariable Long id, Authentication auth, HttpServletRequest httpRequest) {
        Long userId = requireUserId(auth);
        AiScheduledTask task = lockTask(id);
        toggle(task, false);
        taskRepository.save(task);
        afterCommit(() -> confirmations.reconcileDefinition(id));
        afterCommit(() -> schedulerService.cancelTask(id));
        auditLogService.logSync(userId, AuditUsers.name(auth), "DISABLE_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(id), null, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @GetMapping("/{id}/run")
    @PreAuthorize("hasRole('USER')")
    public R<AiScheduleOccurrenceService.ManualReceipt> lookupRun(@PathVariable long id,
            @RequestParam int definitionVersion, Authentication auth, HttpServletRequest request) {
        Long actor = requireUserId(auth);
        AiSchedulerService.requireCreator(requireTask(id), actor);
        String key = singleHeader(request, "Idempotency-Key", "SCHEDULE_RUN_KEY_INVALID");
        return R.ok(occurrences.manualReceipt(id, actor, definitionVersion, key));
    }

    @PostMapping("/{id}/run")
    @PreAuthorize("hasRole('USER')")
    public R<AiScheduleOccurrenceService.ManualReceipt> runNow(@PathVariable Long id,
            @RequestBody(required = false) AiScheduledTaskRequest.Run request,
            Authentication auth, HttpServletRequest httpRequest) {
        Long userId = requireUserId(auth);

        AiScheduledTask task = requireTask(id);
        AiSchedulerService.requireCreator(task, userId);
        String key = singleHeader(httpRequest, "Idempotency-Key", "SCHEDULE_RUN_KEY_INVALID");
        Integer expected = request == null ? null : request.definitionVersion();
        String legacy = singleHeader(httpRequest, "X-Schedule-Definition-Version", "SCHEDULE_DEFINITION_VERSION_INVALID");
        if (legacy != null) {
            long version = legacy.matches("[1-9][0-9]{0,9}") ? Long.parseLong(legacy) : 0;
            if (version == 0 || version > Integer.MAX_VALUE || expected != null && expected != version) {
                throw new BusinessException(400, "SCHEDULE_DEFINITION_VERSION_INVALID");
            }
            // Header-only retries came from the script client and must never start a converted scan.
            if (expected == null && task.isSecurityScan()) {
                throw new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED");
            }
            expected = (int) version;
        }
        if (key != null && expected == null) {
            throw new BusinessException(400, "SCHEDULE_DEFINITION_VERSION_INVALID");
        }
        requireDefinitionVersion(task, expected);
        if (key != null) {
            var existing = occurrences.manualReceipt(id, userId, expected, key);
            if (existing != null && "RECORDED".equals(existing.status())) return R.ok(existing);
        }
        schedulerService.executeScheduledTaskAsync(task, userId, key);

        auditLogService.log(userId, AuditUsers.name(auth), "MANUAL_RUN_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(id), "definitionVersion=" + task.getDefinitionVersion(),
                httpRequest.getRemoteAddr(), "success");

        return R.ok(key == null ? null : occurrences.manualReceipt(id, userId, expected, key));
    }

    private static String singleHeader(HttpServletRequest request, String name, String error) {
        var headers = request.getHeaders(name);
        if (headers == null || !headers.hasMoreElements()) return null;
        String value = headers.nextElement();
        if (headers.hasMoreElements()) throw new BusinessException(400, error);
        return value;
    }

    private static void requireDefinitionVersion(AiScheduledTask task, Integer expected) {
        if (expected == null) return;
        if (expected < 1) throw new BusinessException(400, "SCHEDULE_DEFINITION_VERSION_INVALID");
        if (!expected.equals(task.getDefinitionVersion())) {
            throw new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED");
        }
    }

    @GetMapping("/templates")
    public R<List<Map<String, String>>> getTemplates() {
        List<Map<String, String>> templates = AiSchedulerService.BUILT_IN_TEMPLATES.values().stream()
                .map(t -> Map.of(
                        "type", t.type(),
                        "name", t.name(),
                        "description", t.description(),
                        "script", t.script(),
                        "aiPrompt", t.aiPrompt()
                ))
                .collect(Collectors.toList());
        return R.ok(templates);
    }

    private Long requireUserId(Authentication auth) {
        Long userId = AuditUsers.id(auth);
        if (auth == null || !auth.isAuthenticated() || userId == null || userId <= 0) {
            throw new BusinessException(401, "Authentication required");
        }
        // Disabled or missing accounts are an authorization failure (403), not a login failure.
        users.requireActive(userId);
        return userId;
    }

    private void scheduleAfterCommit(AiScheduledTask task) { afterCommit(()->schedulerService.scheduleTask(task)); }
    private void afterCommit(Runnable action) {
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive())
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization(){
                        @Override public void afterCommit(){action.run();}
                    });
        else action.run();
    }

    private AiScheduledTask requireAccess(Long id, Authentication auth) {
        requireUserId(auth);
        return requireTask(id);
    }

    private AiScheduledTask lockOwned(Long id, Long userId) {
        AiScheduledTask task = lockTask(id);
        AiSchedulerService.requireCreator(task, userId);
        return task;
    }

    private AiScheduledTask lockTask(Long id) {
        return taskRepository.lockById(id).orElseThrow(() -> new BusinessException(404, "NOT_FOUND"));
    }

    private static void advanceVersion(AiScheduledTask task) {
        task.setDefinitionVersion(task.getDefinitionVersion() == null ? 2 : Math.incrementExact(task.getDefinitionVersion()));
    }

    private static void toggle(AiScheduledTask task, boolean enabled) {
        task.setEnabled(enabled);
        advanceVersion(task);
        ScheduledScriptCron.reset(task, Instant.now());
    }

    private AiScheduledTask requireTask(Long id) {
        return taskRepository.findById(id).orElseThrow(() -> new BusinessException(404, "NOT_FOUND"));
    }

    private static void requireCreatorAsExecutor(AiScheduledTaskRequest request, Long creatorId) {
        if (request.getExecutionUserId() != null && !creatorId.equals(request.getExecutionUserId())) {
            throw new BusinessException(400, "SCHEDULE_EXECUTOR_MUST_BE_CREATOR");
        }
    }

    private void applyAiSettings(AiScheduledTask task, AiScheduledTaskRequest request) {
        // Security schedules own their model in securityPolicyJson. Script clients may omit
        // settings on edit to preserve them or send empty strings to restore inheritance.
        if (task.isSecurityScan()) {
            if (request.getSecurityPolicyJson() != null) {
                AiSecurityScanPolicy.parse(json, request.getSecurityPolicyJson());
                task.setSecurityPolicyJson(request.getSecurityPolicyJson());
            }
            task.setAiProvider(null);
            task.setAiModel(null);
            task.setReasoningEffort(null);
            return;
        }
        if (ScheduledScriptIntent.hasParameters(task.getScriptTemplate())) {
            throw new BusinessException(400, "SCHEDULE_PARAMETERS_REQUIRED");
        }
        boolean keepModel = request.getProvider() == null && request.getModel() == null;
        var selection = new AiModelSelection(keepModel ? task.getAiProvider() : request.getProvider(),
                keepModel ? task.getAiModel() : request.getModel(),
                request.getReasoningEffort() == null ? task.getReasoningEffort() : request.getReasoningEffort());
        task.setAiProvider(selection.provider());
        task.setAiModel(selection.model());
        task.setReasoningEffort(selection.reasoningEffort());
    }

    private static void applyCalendar(AiScheduledTask task, AiScheduledTaskRequest request, boolean creating) {
        String zone = request.getTimeZone();
        String stored = ScheduledScriptCron.storedZone(task);
        if (!creating && (zone == null || stored.equals(zone))) {
            task.setTimeZone(ScheduleCalendar.storedZone(stored).getId());
        } else {
            task.setTimeZone(ScheduleCalendar.region(zone == null ? "UTC" : zone).getId());
        }
        if (request.getOverlapPolicy() != null) task.setOverlapPolicy(request.getOverlapPolicy());
    }

    private static Instant nextInstant(AiScheduledTask task) {
        if (!Boolean.TRUE.equals(task.getEnabled()) || task.requiresCreatorReview()) return null;
        try {
            var calendar = ScheduledScriptCron.calendar(task);
            if (task.isSecurityScan()) return calendar.next(Instant.now());
            return task.getScriptDueEpoch() == null ? null : Instant.ofEpochSecond(task.getScriptDueEpoch());
        } catch (BusinessException | java.time.DateTimeException invalidDefinition) {
            return null;
        }
    }

    private AiScheduledTaskVO toVO(AiScheduledTask task) {
        var next = nextInstant(task);
        return AiScheduledTaskVO.builder()
                .id(task.getId())
                .name(task.getName())
                .description(task.getDescription())
                .taskType(task.getTaskType())
                .cronExpression(task.getCronExpression())
                .targetType(task.getTargetType())
                .targetIds(task.getTargetIds())
                .scriptTemplate(task.getScriptTemplate())
                .aiPrompt(task.getAiPrompt())
                .provider(task.getAiProvider())
                .model(task.getAiModel())
                .reasoningEffort(task.getReasoningEffort())
                .enabled(task.getEnabled())
                .lastRunAt(task.getLastRunAt())
                .nextRunAt(next)
                .nextRunAtEpochMs(next == null ? null : next.toEpochMilli())
                .timeZone(ScheduledScriptCron.storedZone(task))
                .overlapPolicy(task.getOverlapPolicy())
                .createdBy(task.getCreatedBy())
                .executionUserId(task.executionActor())
                .creatorReviewRequired(task.requiresCreatorReview())
                .createdAt(task.getCreatedAt())
                .notifyStrategy(task.getNotifyStrategy())
                .notifyChannels(task.getNotifyChannels())
                .notifyAiPrompt(task.getNotifyAiPrompt())
                .securityPolicyJson(task.getSecurityPolicyJson())
                .definitionVersion(task.getDefinitionVersion())
                .updatedAt(task.getUpdatedAt())
                .build();
    }
}
