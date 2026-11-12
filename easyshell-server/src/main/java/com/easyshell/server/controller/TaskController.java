package com.easyshell.server.controller;

import com.easyshell.server.security.AuditUsers;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.common.utils.ScriptParameterUtils;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.model.vo.TaskRiskAssessmentVO;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.workflow.controller.WorkflowAccess;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/v1/task")
@RequiredArgsConstructor
public class TaskController {

    private final TaskService taskService;
    private final AuditLogService auditLogService;
    private final CommandRiskEngine riskEngine;
    private final ScriptAccess scriptAccess;
    private final TaskRepository taskRepository;
    private final ClusterService clusterService;
    private final TagService tagService;
    private final ObjectMapper objectMapper;
    private final WorkflowNodeRunRepository nodeRunRepository;
    private final WorkflowAccess workflowAccess;
    private final HostAclService hostAclService;
    private final HostIdentityService hostIdentityService;
    private final AgentRepository agentRepository;
    private final TaskTargetSnapshotRepository targetSnapshots;
    private final TaskAccessQueryRepository taskAccessQueries;

    private com.easyshell.server.security.LiteUserAccess liteUsers;

    @org.springframework.beans.factory.annotation.Autowired
    void setLiteUsers(com.easyshell.server.security.LiteUserAccess liteUsers) { this.liteUsers = liteUsers; }

    @PostMapping
    public R<?> create(@Valid @RequestBody TaskCreateRequest request, Authentication auth,
                          HttpServletRequest httpRequest) {
        try {
            return createTask(request, auth, httpRequest);
        } catch (BusinessException e) {
            if (e.getCode() == 449) {
                // A later dispatch assessment can fail after the initial one, and its
                // exception message may contain a user-configured literal rule/command.
                throw new BusinessException(449, "需人工确认");
            }
            throw e;
        }
    }

    private R<?> createTask(TaskCreateRequest request, Authentication auth, HttpServletRequest httpRequest) {
        Long userId = scriptActor(auth);

        String scriptContent = request.getScriptContent();
        if (request.getScriptId() != null) {
            Script script = scriptAccess.requireRead(userId, request.getScriptId());
            rejectAmbiguousScript(request);
            scriptContent = script.getContent();
            request.setScriptType(script.getScriptType());
        }

        if (scriptContent != null && request.getParameters() != null && !request.getParameters().isEmpty()) {
            if (!ScriptParameterUtils.findMissingParameters(scriptContent, request.getParameters()).isEmpty()) {
                throw new BusinessException(400, "Missing parameter values");
            }
            scriptContent = ScriptParameterUtils.substituteParameters(scriptContent, request.getParameters());
            request.setScriptContent(scriptContent);
            request.setScriptId(null);
            request.setParameters(null);
        }

        if (scriptContent != null && !scriptContent.isBlank()) {
            RiskAssessment risk = riskEngine.assessScript(scriptContent);
            if (risk.getOverallRisk() != RiskLevel.LOW) {
                // Return 449 with risk assessment data so frontend can prompt for approval.
                // Anything that is not explicitly low risk must go through the approval flow,
                // otherwise the MEDIUM gate could be bypassed by posting a task directly.
                TaskRiskAssessmentVO response = TaskRiskAssessmentVO.from(risk);
                return R.of(449, response.getExplanation(), response);
            }
        }

        Task task = taskService.createAndDispatch(request, userId);
        auditLogService.log(userId, AuditUsers.name(auth), "CREATE_TASK", "task",
                task.getId(), request.getName(), httpRequest.getRemoteAddr(), "success");
        return R.ok(task);
    }

    @PostMapping("/submit-approval")
    @Transactional
    public R<Task> submitForApproval(@Valid @RequestBody TaskCreateRequest request, Authentication auth,
                                     HttpServletRequest httpRequest) {
        return R.ok(taskService.submitForConfirmation(request, scriptActor(auth), "manual", httpRequest.getRemoteAddr()));
    }

    @GetMapping("/list")
    public R<List<Task>> list(Authentication auth) {
        return R.ok(taskAccessQueries.list(scriptActor(auth)));
    }

    @GetMapping("/page")
    public R<Page<Task>> page(
            @RequestParam(required = false) Integer status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            Authentication auth) {
        return R.ok(taskAccessQueries.page(scriptActor(auth), status, page, size));
    }

    @GetMapping("/{taskId}")
    public R<TaskDetailVO> detail(@PathVariable String taskId, Authentication auth) {
        scriptActor(auth);
        TaskDetailVO detail = taskService.getTaskDetail(taskId);
        var nodes = nodeRunRepository.findByTaskId(taskId);
        if (nodes != null && !nodes.isEmpty()) {
            var node = nodes.get(0);
            detail.setWorkflowSource(new TaskDetailVO.WorkflowSource(node.getRunId(), node.getNodeKey(), node.getAttempt()));
        }
        return R.ok(detail);
    }

    @GetMapping("/agent/{agentId}/jobs")
    public R<List<Job>> agentJobs(@PathVariable String agentId, Authentication auth) {
        return R.ok(taskAccessQueries.agentJobs(scriptActor(auth), agentId));
    }

    private Long scriptActor(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Long userId)) {
            throw new BusinessException(401, "Authentication required");
        }
        liteUsers.requireActive(userId);
        return userId;
    }

    private void rejectAmbiguousScript(TaskCreateRequest request) {
        if (request.getScriptContent() != null) {
            throw new BusinessException(400, "Specify either scriptId or scriptContent");
        }
    }

}
