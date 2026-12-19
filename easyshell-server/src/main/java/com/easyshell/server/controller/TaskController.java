package com.easyshell.server.controller;

import com.easyshell.server.common.query.ListQuery;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.model.vo.TaskSummaryVO;
import com.easyshell.server.model.vo.TaskRiskAssessmentVO;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.TaskPreparation;
import com.easyshell.server.service.TaskService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.common.time.ViewerTime;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/v1/task")
@RequiredArgsConstructor
public class TaskController {

    private final TaskService taskService;
    private final AuditLogService auditLogService;
    private final WorkflowNodeRunRepository nodeRunRepository;
    private final TaskAccessQueryRepository taskAccessQueries;

    @PostMapping
    public R<?> create(@Valid @RequestBody TaskCreateRequest request, @CurrentUser ActiveUser actor,
                          HttpServletRequest httpRequest) {
        try {
            return createTask(request, actor, httpRequest);
        } catch (BusinessException e) {
            if (e.getCode() == 449) {
                // A later dispatch assessment can fail after the initial one, and its
                // exception message may contain a user-configured literal rule/command.
                throw new BusinessException(449, "需人工确认");
            }
            throw e;
        }
    }

    private R<?> createTask(TaskCreateRequest request, ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();

        // Display-only preparation. The unique dispatch gate still lives in createAndDispatch.
        TaskPreparation preparation = taskService.prepare(request, userId);
        RiskAssessment risk = preparation.riskAssessment();
        if (risk != null && risk.getOverallRisk() != RiskLevel.LOW) {
            // Return 449 with risk assessment data so frontend can prompt for approval.
            // Anything that is not explicitly low risk must go through the approval flow,
            // otherwise the MEDIUM gate could be bypassed by posting a task directly.
            TaskRiskAssessmentVO response = TaskRiskAssessmentVO.from(risk);
            return R.of(449, response.getExplanation(), response);
        }

        Task task = taskService.createAndDispatch(preparation.request(), userId);
        auditLogService.log(userId, actor.username(), "CREATE_TASK", "task",
                task.getId(), request.getName(), httpRequest.getRemoteAddr(), "success");
        return R.ok(task);
    }

    @PostMapping("/submit-approval")
    public R<Task> submitForApproval(@Valid @RequestBody TaskCreateRequest request, @CurrentUser ActiveUser actor,
                                     HttpServletRequest httpRequest) {
        return R.ok(taskService.submitForConfirmation(request, actor.id(), "manual", httpRequest.getRemoteAddr()));
    }

    @GetMapping("/page")
    public R<Page<TaskSummaryVO>> page(
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String riskLevel,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam java.util.Map<String, String> params,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @CurrentUser ActiveUser actor) {
        Page<Task> tasks = taskAccessQueries.page(actor.id(), status, q, source, riskLevel,
                StorageTime.parse(from), StorageTime.parse(to), page, size, ListQuery.of(params,
                        java.util.Map.of("name", "t.name", "status", "t.status", "progress", "t.success_count",
                                "createdBy", "t.created_by"), java.util.Map.of("createdAt", "t.created_at"),
                        java.util.Set.of("status", "createdBy", "progress")));
        return R.ok(tasks.map(TaskSummaryVO::from));
    }

    @GetMapping("/stats")
    public R<TaskAccessQueryRepository.TaskStats> stats(@CurrentUser ActiveUser actor) {
        return R.ok(taskAccessQueries.stats(actor.id(), ViewerTime.today()));
    }

    @GetMapping("/{taskId}")
    public R<TaskDetailVO> detail(@PathVariable String taskId, @CurrentUser ActiveUser actor) {
        TaskDetailVO detail = taskAccessQueries.detail(actor.id(), taskId)
                .orElseThrow(() -> new BusinessException(404, "Task not found"));
        Task task = detail.getTask();
        if (Objects.equals(actor.id(), task.getCreatedBy())) {
            var summary = taskService.confirmationSummary(task.getId());
            if (summary != null && actor.id().equals(summary.submittedBy())) detail.setConfirmation(summary);
        }
        var nodes = nodeRunRepository.findByTaskId(task.getId());
        if (nodes != null && !nodes.isEmpty()) {
            var node = nodes.get(0);
            detail.setWorkflowSource(new TaskDetailVO.WorkflowSource(node.getRunId(), node.getNodeKey(), node.getAttempt()));
        }
        return R.ok(detail);
    }

    @GetMapping("/agent/{agentId}/jobs")
    public R<List<Job>> agentJobs(@PathVariable String agentId, @CurrentUser ActiveUser actor) {
        return R.ok(taskAccessQueries.agentJobs(actor.id(), agentId));
    }

}
