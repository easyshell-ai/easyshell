package com.easyshell.server.ai.controller;

import com.easyshell.server.security.AuditUsers;
import com.easyshell.server.ai.model.dto.AiAlertRequest;
import com.easyshell.server.ai.model.dto.AiScheduledTaskRequest;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.model.vo.AiAlertAnalysis;
import com.easyshell.server.ai.model.vo.AiScheduledTaskVO;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiAlertResponder;
import com.easyshell.server.ai.service.AiSchedulerService;
import com.easyshell.server.ai.service.SecurityScanPlanKey;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.service.AuditLogService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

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
    private final AiAlertResponder alertResponder;
    private final AuditLogService auditLogService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;

    @GetMapping
    @PreAuthorize("hasRole('USER')")
    public R<List<AiScheduledTaskVO>> list(Authentication auth) {
        Long userId = requireUserId(auth);
        List<AiScheduledTask> tasks = taskRepository.findAllByOrderByCreatedAtDesc();
        List<AiScheduledTaskVO> vos = tasks.stream().map(this::toVO).collect(Collectors.toList());
        return R.ok(vos);
    }

    @GetMapping("/{id}/occurrences")
    @PreAuthorize("hasRole('USER')")
    public R<List<AiScheduleOccurrenceService.Occurrence>> occurrences(@PathVariable Long id,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        taskRepository.findById(id).orElseThrow(() -> new BusinessException(404, "定时任务不存在"));
        return R.ok(occurrences.list(id, limit));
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
        task.setEnabled(request.getEnabled() != null ? request.getEnabled() : true);
        task.setNotifyStrategy(request.getNotifyStrategy());
        task.setNotifyChannels(request.getNotifyChannels());
        task.setNotifyAiPrompt(request.getNotifyAiPrompt());
        task.setTimeZone(normalizeZone(request.getTimeZone()));
        task.setSecurityPolicyJson(request.getSecurityPolicyJson());
        task.setDefinitionVersion(1);
        task.setCreatedBy(userId);
        Long executionActor=request.getExecutionUserId()!=null ? request.getExecutionUserId() : userId;
        users.requireActive(executionActor);
        task.setExecutionUserId(executionActor);

        task = taskRepository.save(task);

        if (task.getEnabled()) {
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
        AiScheduledTask task = requireAccess(id, auth);
        String cronExpression = AiSchedulerService.normalizeCronExpression(request.getCronExpression());
        if (request.getExecutionUserId()!=null) {
            users.requireActive(request.getExecutionUserId());
            task.setExecutionUserId(request.getExecutionUserId());
        }

        task.setName(request.getName());
        task.setDescription(request.getDescription());
        task.setTaskType(request.getTaskType());
        task.setCronExpression(cronExpression);
        task.setTargetType(request.getTargetType());
        task.setTargetIds(request.getTargetIds());
        task.setScriptTemplate(request.getScriptTemplate());
        task.setAiPrompt(request.getAiPrompt());
        task.setNotifyStrategy(request.getNotifyStrategy());
        task.setNotifyChannels(request.getNotifyChannels());
        task.setNotifyAiPrompt(request.getNotifyAiPrompt());
        task.setTimeZone(normalizeZone(request.getTimeZone()));
        if (request.getSecurityPolicyJson() != null) {
            task.setSecurityPolicyJson(request.getSecurityPolicyJson());
        }
        // Occurrence keys include the definition version, so an update must never reuse the
        // previous plan-time key with a different objective, scope or target definition.
        int nextDefinitionVersion = task.getDefinitionVersion() == null ? 2 : task.getDefinitionVersion() + 1;
        task.setDefinitionVersion(nextDefinitionVersion);
        if (request.getEnabled() != null) {
            task.setEnabled(request.getEnabled());
        }

        task = taskRepository.save(task);

        AiScheduledTask updated=task;
        afterCommit(()->{schedulerService.cancelTask(id);if(Boolean.TRUE.equals(updated.getEnabled())) schedulerService.scheduleTask(updated);});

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

        AiScheduledTask task = requireAccess(id, auth);

        afterCommit(()->schedulerService.cancelTask(id));
        taskRepository.deleteById(id);

        auditLogService.logSync(userId, AuditUsers.name(auth), "DELETE_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(id), "删除定时任务: " + task.getName(),
                httpRequest.getRemoteAddr(), "success");

        return R.ok();
    }

    @PostMapping("/{id}/enable")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<Void> enable(@PathVariable Long id, Authentication auth, HttpServletRequest httpRequest) {
        AiScheduledTask task = requireAccess(id, auth);
        task.setEnabled(true);
        taskRepository.save(task);
        scheduleAfterCommit(task);
        auditLogService.logSync(requireUserId(auth), AuditUsers.name(auth), "ENABLE_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(id), null, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @PostMapping("/{id}/disable")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<Void> disable(@PathVariable Long id, Authentication auth, HttpServletRequest httpRequest) {
        AiScheduledTask task = requireAccess(id, auth);
        task.setEnabled(false);
        taskRepository.save(task);
        afterCommit(()->schedulerService.cancelTask(id));
        auditLogService.logSync(requireUserId(auth), AuditUsers.name(auth), "DISABLE_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(id), null, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @PostMapping("/{id}/run")
    @PreAuthorize("hasRole('USER')")
    public R<Void> runNow(@PathVariable Long id, Authentication auth, HttpServletRequest httpRequest) {
        Long userId = requireUserId(auth);

        AiScheduledTask task = requireAccess(id, auth);

        schedulerService.executeScheduledTaskAsync(id, userId);

        auditLogService.log(userId, AuditUsers.name(auth), "MANUAL_RUN_SCHEDULED_TASK", "ai_scheduled_task",
                String.valueOf(id), "手动执行定时任务: " + task.getName(),
                httpRequest.getRemoteAddr(), "success");

        return R.ok();
    }

    public record ExecutionAccountRequest(Long executionUserId) { }

    @PutMapping("/{id}/execution-account")
    @PreAuthorize("hasRole('USER')")
    @org.springframework.transaction.annotation.Transactional
    public R<AiScheduledTaskVO> rebindExecutionAccount(@PathVariable Long id,
            @RequestBody ExecutionAccountRequest body, Authentication auth, HttpServletRequest httpRequest) {
        Long actor=requireUserId(auth);
        if(body==null || body.executionUserId()==null) throw new BusinessException(400,"Execution account required");
        users.requireActive(body.executionUserId());
        var task=requireAccess(id,auth);
        task.setExecutionUserId(body.executionUserId());taskRepository.save(task);
        auditLogService.logSync(actor,AuditUsers.name(auth),"REBIND_SCHEDULED_EXECUTION_ACCOUNT","ai_scheduled_task",
                String.valueOf(id),"executionAccount="+body.executionUserId(),httpRequest.getRemoteAddr(),"success");
        return R.ok(toVO(task));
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

    @PostMapping("/alert/analyze")
    public R<AiAlertAnalysis> analyzeAlert(@RequestBody AiAlertRequest request) {
        AiAlertAnalysis analysis = alertResponder.analyzeAlert(request);
        return R.ok(analysis);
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
        return taskRepository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "定时任务不存在"));
    }

    private static String normalizeZone(String value) {
        String zone = value == null || value.isBlank() ? "Asia/Shanghai" : value.trim();
        try { java.time.ZoneId.of(zone); } catch (RuntimeException invalid) {
            throw new BusinessException(400, "无效的时区");
        }
        return zone;
    }

    private AiScheduledTaskVO toVO(AiScheduledTask task) {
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
                .enabled(task.getEnabled())
                .lastRunAt(task.getLastRunAt())
                .nextRunAt(task.isSecurityScan()
                        ? SecurityScanPlanKey.nextRunAt(task, java.time.Instant.now()) : task.getNextRunAt())
                .timeZone(task.getTimeZone() == null ? "Asia/Shanghai" : task.getTimeZone())
                .createdBy(task.getCreatedBy())
                .executionUserId(task.executionActor())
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
