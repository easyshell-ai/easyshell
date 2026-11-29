package com.easyshell.server.workflow.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Global business access. Execution evidence is checked at execution, never when reading history. */
@Component
public class WorkflowAccess {
    static final String ACTION_DENIED = "WORKFLOW_ACCESS_DENIED";
    private final WorkflowRepository workflows;
    private final WorkflowRunRepository runs;
    @Autowired
    private com.easyshell.server.workflow.service.WorkflowDispatchApprovalAccessService dispatchApprovals;

    public WorkflowAccess(WorkflowRepository workflows, WorkflowRunRepository runs, AuditLogService audit) {
        this.workflows = workflows;
        this.runs = runs;
    }

    // Identity is resolved once by @CurrentUser; these methods only enforce resource access.
    public Workflow requireWorkflowOwner(Long id, ActiveUser user) {
        requireIdentity(user);
        return workflows.findById(id).orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND"));
    }

    public WorkflowRun requireRunAccess(String id, ActiveUser user) {
        return requireRunControl(id, user);
    }

    public WorkflowRun requireRunControl(String id, ActiveUser user) {
        requireIdentity(user);
        return runs.findById(id).orElseThrow(() -> new BusinessException(404, "RUN_NOT_FOUND"));
    }

    public void requireApprovalAdmin(ActiveUser user) {
        requireIdentity(user);
    }

    public void requireApprovalAdmin(ActiveUser user, WorkflowApproval approval) {
        Long actor = requireIdentity(user);
        if (approval == null) throw new BusinessException(404, "APPROVAL_NOT_FOUND");
        // A script confirmation is the execution account's exact intent, not a global approval grant.
        if ("script-exec".equals(approval.getNodeType())) {
            WorkflowRun run = requireRunControl(approval.getRunId(), user);
            if (!actor.equals(run.getStartedBy())) {
                throw new BusinessException(403, "WORKFLOW_CONFIRMATION_ACCOUNT_MISMATCH");
            }
        }
    }

    public boolean canControlApproval(ActiveUser user, WorkflowApproval approval) {
        Long actor = requireIdentity(user);
        if (approval == null) return false;
        return !"script-exec".equals(approval.getNodeType()) || runs.findById(approval.getRunId())
                .map(run -> actor.equals(run.getStartedBy())).orElse(false);
    }

    public boolean canViewApproval(ActiveUser user, WorkflowApproval approval) {
        requireIdentity(user);
        return approval != null;
    }

    public record ApprovalCapabilities(boolean canApprove, boolean canReject,
                                       String approveUnavailableReason, String rejectUnavailableReason) {
        public static ApprovalCapabilities unavailable(String reason) {
            return new ApprovalCapabilities(false, false, reason, reason);
        }
    }

    /** Advisory response metadata only; POST and dispatch retain their authoritative checks. */
    public ApprovalCapabilities approvalCapabilities(ActiveUser user, WorkflowApproval approval) {
        return approvalCapabilities(user, approval, null);
    }

    public ApprovalCapabilities approvalCapabilities(ActiveUser user, WorkflowApproval approval,
                                                     java.util.Map<String, WorkflowRun> preloadedRuns) {
        try {
            Long actor = requireIdentity(user);
            if (approval == null) return ApprovalCapabilities.unavailable("APPROVAL_DATA_UNAVAILABLE");
            if (!"pending".equals(approval.getStatus()))
                return ApprovalCapabilities.unavailable("APPROVAL_NOT_PENDING");
            if (approval.getExpiresAt() == null || !approval.getExpiresAt().isAfter(java.time.LocalDateTime.now()))
                return ApprovalCapabilities.unavailable("APPROVAL_EXPIRED");
            WorkflowRun run = preloadedRuns == null
                    ? runs.findById(approval.getRunId()).orElse(null)
                    : preloadedRuns.get(approval.getRunId());
            if (run == null || !java.util.Set.of("running", "waiting").contains(run.getStatus())
                    || !Boolean.FALSE.equals(run.getCancelRequested()))
                return ApprovalCapabilities.unavailable("RUN_NOT_ACTIONABLE");
            if ("script-exec".equals(approval.getNodeType())) {
                if (!actor.equals(run.getStartedBy()))
                    return ApprovalCapabilities.unavailable("CONFIRMATION_ACCOUNT_MISMATCH");
                boolean confirm = dispatchApprovals.canConfirm(actor, approval);
                return new ApprovalCapabilities(confirm, true,
                        confirm ? null : "DISPATCH_INTENT_UNVERIFIABLE", null);
            }
            if (!"approval".equals(approval.getNodeType()))
                return ApprovalCapabilities.unavailable("APPROVAL_DATA_UNAVAILABLE");
            return new ApprovalCapabilities(true, true, null, null);
        } catch (RuntimeException unavailable) {
            return ApprovalCapabilities.unavailable("APPROVAL_DATA_UNAVAILABLE");
        }
    }

    public void requireApprovalContentAccess(ActiveUser user, WorkflowApproval approval) {
        requireApprovalAdmin(user, approval);
    }

    private static Long requireIdentity(ActiveUser user) {
        if (user == null || user.id() == null || user.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        return user.id();
    }
}
