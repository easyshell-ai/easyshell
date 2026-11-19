package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiExecutionRequest;
import com.easyshell.server.ai.model.vo.AiExecutionResult;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.common.utils.ScriptParameterUtils;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiExecutionService {

    private final CommandRiskEngine riskEngine;
    private final TaskService taskService;
    private final TaskRepository taskRepository;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final com.easyshell.server.service.DispatchProvenanceCodec provenanceCodec =
            new com.easyshell.server.service.DispatchProvenanceCodec();

    private com.easyshell.server.security.LiteUserAccess liteUsers;

    @org.springframework.beans.factory.annotation.Autowired
    void setLiteUsers(com.easyshell.server.security.LiteUserAccess liteUsers) { this.liteUsers = liteUsers; }

    @Transactional
    public AiExecutionResult execute(AiExecutionRequest request) {
        String actorName = liteUsers.requireActive(request.getUserId()).getUsername();
        // Substitute parameters before risk assessment so risk engine evaluates actual values
        String scriptContent = request.getScriptContent();
        if (request.getParameters() != null && !request.getParameters().isEmpty()) {
            if (!ScriptParameterUtils.findMissingParameters(scriptContent, request.getParameters()).isEmpty()) {
                throw new com.easyshell.server.common.exception.BusinessException(400, "Missing parameter values");
            }
            scriptContent = ScriptParameterUtils.substituteParameters(scriptContent, request.getParameters());
            request.setScriptContent(scriptContent);
            request.setParameters(null);
        }

        RiskAssessment risk = riskEngine.assessScript(request.getScriptContent());

        auditLogService.logSync(
                request.getUserId(), actorName,
                "AI_SCRIPT_ASSESS", "ai_execution",
                null, "风险等级: " + risk.getOverallRisk(),
                request.getSourceIp(), "info"
        );

        return switch (risk.getOverallRisk()) {
            case BANNED -> {
                yield AiExecutionResult.rejected("脚本命中禁止执行的风险规则");
            }

            case HIGH -> {
                Task task = createPendingApprovalTask(request, risk);
                yield AiExecutionResult.pendingApproval(task.getId(),
                        "脚本包含高危命令，需要人工确认后执行",
                        Collections.emptyList());
            }

            case MEDIUM -> {
                Task task = createPendingApprovalTask(request, risk);
                yield AiExecutionResult.pendingApproval(task.getId(),
                        "脚本需要人工确认后执行",
                        Collections.emptyList());
            }

            case LOW -> {
                Task task = executeDirectly(request);
                auditLogService.logSync(
                        request.getUserId(), actorName,
                        "AI_AUTO_EXECUTE", "task",
                        task.getId(), "AI 自主执行低风险脚本",
                        request.getSourceIp(), "success"
                );
                yield AiExecutionResult.executed(task.getId());
            }
        };
    }

    public List<Task> getPendingApprovals() {
        return taskRepository.findByApprovalStatusOrderByCreatedAtDesc("pending");
    }

    public List<Task> getApprovalHistory(String status) {
        List<String> statuses = switch (status == null ? "all" : status) {
            case "pending" -> List.of("pending");
            case "approved" -> List.of("approved");
            case "rejected" -> List.of("rejected");
            case "expired" -> List.of("expired");
            default -> List.of("pending", "approved", "rejected", "expired");
        };
        return taskRepository.findByApprovalStatusInOrderByCreatedAtDesc(statuses).stream().limit(100).toList();
    }

    /** Session-scoped pending/expired approvals, derived from the frozen dispatch provenance. */
    public List<com.easyshell.server.ai.model.vo.PendingApprovalVO> getPendingApprovalsForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return List.of();
        var cutoff = java.time.LocalDateTime.now().minusMinutes(15);
        return taskRepository.findByApprovalStatusInOrderByCreatedAtDesc(List.of("pending", "expired")).stream()
                .filter(task -> !"expired".equals(task.getApprovalStatus())
                        || task.getCreatedAt() == null || task.getCreatedAt().isAfter(cutoff))
                .filter(task -> {
                    try {
                        var provenance = provenanceCodec.decode(task.getProvenanceJson());
                        return sessionId.equals(provenance.sessionId())
                                || (provenance.source() != null && sessionId.equals(provenance.source().id()));
                    } catch (RuntimeException invalidOrLegacy) {
                        return false;
                    }
                }).map(task -> {
                    var confirmation = confirmationSummary(task.getId());
                    return new com.easyshell.server.ai.model.vo.PendingApprovalVO(
                            task.getId(), task.getName(), task.getRiskLevel(), task.getApprovalStatus(),
                            task.getCreatedAt() == null ? null : task.getCreatedAt().toString(), sessionId,
                            confirmation == null ? null : confirmation.id(),
                            confirmation == null ? task.getApprovalStatus() : confirmation.status(),
                            confirmation == null || confirmation.expiresAt() == null ? null : confirmation.expiresAt().toString(),
                            confirmation != null && confirmation.confirmable(),
                            confirmation == null ? null : confirmation.dispatchedTaskId());
                }).toList();
    }

    private com.easyshell.server.model.vo.TaskDetailVO.Confirmation confirmationSummary(String taskId) {
        try {
            return taskService.confirmationSummary(taskId);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    @Transactional
    public void approveExecution(String taskId, Long userId) {
        taskService.confirmExecution(taskId, userId);
    }

    @Transactional
    public void rejectExecution(String taskId, Long userId) {
        taskService.rejectExecution(taskId, userId);
    }

    private Task executeDirectly(AiExecutionRequest request) {
        TaskCreateRequest taskReq = new TaskCreateRequest();
        taskReq.setName("[AI] " + (request.getDescription() != null ? request.getDescription() : "自动执行"));
        taskReq.setScriptContent(request.getScriptContent());
        taskReq.setAgentIds(request.getAgentIds());
        taskReq.setTimeoutSeconds(request.getTimeoutSeconds() != null ? request.getTimeoutSeconds() : 60);
        taskReq.setParameters(request.getParameters());

        Task task = request.getSessionId() == null
                ? taskService.createAndDispatch(taskReq, request.getUserId())
                : taskService.createAndDispatch(taskReq, request.getUserId(),
                        DispatchSource.chatSession(request.getSessionId(), request.getSourceIp()), null);
        task.setSource("ai_auto");
        task.setRiskLevel("LOW");
        taskRepository.save(task);
        return task;
    }

    private Task createPendingApprovalTask(AiExecutionRequest request, RiskAssessment risk) {
        TaskCreateRequest task = new TaskCreateRequest();
        task.setName("[AI] " + (request.getDescription() == null ? "待确认脚本" : request.getDescription()));
        task.setScriptContent(request.getScriptContent());
        task.setAgentIds(request.getAgentIds());
        task.setTimeoutSeconds(request.getTimeoutSeconds() == null ? 60 : request.getTimeoutSeconds());
        return request.getSessionId() == null
                ? taskService.submitForConfirmation(task, request.getUserId(), "ai_auto", request.getSourceIp())
                : taskService.submitForConfirmation(task, request.getUserId(), "ai_auto",
                        request.getSourceIp(), DispatchSource.chatSession(request.getSessionId(), request.getSourceIp()), null);
    }

}
