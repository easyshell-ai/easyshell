package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiExecutionRequest;
import com.easyshell.server.ai.model.vo.AiChatSessionVO.OpsSession;
import com.easyshell.server.ai.model.vo.AiExecutionResult;
import com.easyshell.server.ai.model.vo.ApprovalTaskVO;
import com.easyshell.server.ai.model.vo.PendingApprovalVO;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.common.utils.ScriptParameterUtils;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO.Confirmation;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    private AiOpsRepairService opsRepairs;

    @org.springframework.beans.factory.annotation.Autowired
    void setLiteUsers(com.easyshell.server.security.LiteUserAccess liteUsers) { this.liteUsers = liteUsers; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOpsRepairs(AiOpsRepairService opsRepairs) { this.opsRepairs = opsRepairs; }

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

    public long pendingApprovalCount() {
        return taskRepository.countByApprovalStatus("pending");
    }

    public List<ApprovalTaskVO> approvalInbox(String status) {
        List<String> statuses = switch (status == null ? "all" : status) {
            case "pending" -> List.of("pending");
            case "approved" -> List.of("approved");
            case "rejected" -> List.of("rejected");
            case "expired" -> List.of("expired");
            default -> List.of("pending", "approved", "rejected", "expired");
        };
        var page = "pending".equals(status) ? Pageable.unpaged() : Pageable.ofSize(100);
        var rows = taskRepository.findByApprovalStatusInOrderByCreatedAtDescIdDesc(statuses, page);
        var confirmations = summaries(rows.stream().filter(row -> "pending".equals(row.approvalStatus()))
                .map(TaskRepository.InboxTask::id).toList());
        return rows.stream().map(row -> ApprovalTaskVO.from(row, confirmations.get(row.id()))).toList();
    }

    /** Session-scoped pending/expired approvals, derived from the frozen dispatch provenance. */
    public List<PendingApprovalVO> getPendingApprovalsForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return List.of();
        return getPendingApprovalsForSessions(Set.of(sessionId));
    }

    /** Pending/expired approvals for a session tree, resolved once from the frozen provenance. */
    public List<PendingApprovalVO> getPendingApprovalsForSessions(java.util.Collection<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) return List.of();
        var candidates = approvalCandidates(sessionIds);
        var confirmations = summaries(candidates.stream().map(candidate -> candidate.task().getId()).toList());
        return candidates.stream().map(row -> approvalView(row, confirmations.get(row.task().getId()))).toList();
    }

    private record ApprovalCandidate(Task task, String sessionId, OpsSession opsSession) {}

    private List<ApprovalCandidate> approvalCandidates(java.util.Collection<String> sessionIds) {
        var scope = new java.util.HashSet<>(sessionIds);
        if (scope.isEmpty()) return List.of();
        var cutoff = java.time.LocalDateTime.now().minusMinutes(15);
        var result = new java.util.ArrayList<ApprovalCandidate>();
        for (Task task : taskRepository.findByApprovalStatusInOrderByCreatedAtDesc(List.of("pending", "expired"))) {
            if ("expired".equals(task.getApprovalStatus()) && task.getCreatedAt() != null
                    && !task.getCreatedAt().isAfter(cutoff)) continue;
            try {
                var provenance = provenanceCodec.decode(task.getProvenanceJson());
                // A team work ID belongs to a different namespace than its chat session ID.
                String session = provenance.sessionId();
                if (session == null || !scope.contains(session)) continue;
                boolean incident = provenance.incident() != null || AiOpsRepairService.SOURCE.equals(task.getSource());
                result.add(new ApprovalCandidate(task, session, incident ? OpsSession.INCIDENT : null));
            } catch (RuntimeException invalidOrLegacy) {
                // Invalid or legacy provenance never authorizes an approval projection.
            }
        }
        return result;
    }

    private PendingApprovalVO approvalView(ApprovalCandidate candidate, Confirmation confirmation) {
        Task task = candidate.task();
        var repair = AiOpsRepairService.SOURCE.equals(task.getSource()) && opsRepairs != null && task.getCreatedBy() != null
                ? opsRepairs.review(task.getId(), task.getCreatedBy(), task.getRiskLevel()) : null;
        return new PendingApprovalVO(
                task.getId(), task.getName(), task.getRiskLevel(), task.getApprovalStatus(),
                ChatTimestamps.toOffsetIso(task.getCreatedAt()), candidate.sessionId(),
                confirmation == null ? null : confirmation.id(),
                confirmation == null ? task.getApprovalStatus() : confirmation.status(),
                confirmation == null ? null : ChatTimestamps.toOffsetIso(confirmation.expiresAt()),
                confirmation != null && confirmation.confirmable(),
                confirmation == null ? null : confirmation.dispatchedTaskId(),
                task.getSource(), confirmation != null && confirmation.confirmable() && repair != null && repair.eligible(),
                repair == null ? null : repair.repairEvidence(), candidate.opsSession());
    }

    private Map<String, Confirmation> summaries(List<String> taskIds) {
        if (taskIds.isEmpty()) return Map.of();
        try {
            return taskService.confirmationSummaries(taskIds);
        } catch (RuntimeException unavailable) {
            log.warn("Confirmation summaries unavailable for {} tasks", taskIds.size());
            return Map.of();
        }
    }

    @Transactional
    public void approveExecution(String taskId, Long userId) {
        taskService.confirmExecution(taskId, userId);
    }

    @Transactional
    public void approveExecution(String taskId, Long userId,
            com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision decision) {
        taskService.confirmExecution(taskId, userId, decision);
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
