package com.easyshell.server.workflow.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/** Global business access. Execution evidence is checked at execution, never when reading history. */
@Component
public class WorkflowAccess {
    static final String ACTION_DENIED = "WORKFLOW_ACCESS_DENIED";
    private final WorkflowRepository workflows;
    private final WorkflowRunRepository runs;
    @Autowired
    private LiteUserAccess users;
    @Autowired
    private com.easyshell.server.workflow.service.WorkflowDispatchApprovalAccessService dispatchApprovals;

    public WorkflowAccess(WorkflowRepository workflows, WorkflowRunRepository runs, AuditLogService audit) {
        this.workflows = workflows;
        this.runs = runs;
    }

    public Long requireUser(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Long id)) {
            throw new BusinessException(403, "WORKFLOW_FORBIDDEN: 需要有效用户账号");
        }
        users.requireActive(id);
        return id;
    }

    // Keep the existing entry points while callers migrate; names do not imply ownership checks.
    public Workflow requireWorkflowOwner(Long id, Authentication auth) {
        requireUser(auth);
        return workflows.findById(id).orElseThrow(() -> new BusinessException(404, "WORKFLOW_NOT_FOUND"));
    }

    public WorkflowRun requireRunAccess(String id, Authentication auth) {
        return requireRunControl(id, auth);
    }

    public WorkflowRun requireRunControl(String id, Authentication auth) {
        requireUser(auth);
        return runs.findById(id).orElseThrow(() -> new BusinessException(404, "RUN_NOT_FOUND"));
    }

    public void requireApprovalAdmin(Authentication auth) {
        requireUser(auth);
    }

    public void requireApprovalAdmin(Authentication auth, WorkflowApproval approval) {
        Long actor = requireUser(auth);
        if (approval == null) throw new BusinessException(404, "APPROVAL_NOT_FOUND");
        // A script confirmation is the execution account's exact intent, not a global approval grant.
        if ("script-exec".equals(approval.getNodeType())) {
            WorkflowRun run = requireRunControl(approval.getRunId(), auth);
            if (!actor.equals(run.getStartedBy())) {
                throw new BusinessException(403, "WORKFLOW_CONFIRMATION_ACCOUNT_MISMATCH");
            }
        }
    }

    public boolean canControlApproval(Authentication auth, WorkflowApproval approval) {
        Long actor = requireUser(auth);
        if (approval == null) return false;
        return !"script-exec".equals(approval.getNodeType()) || runs.findById(approval.getRunId())
                .map(run -> actor.equals(run.getStartedBy())).orElse(false);
    }

    public boolean canViewApproval(Authentication auth, WorkflowApproval approval) {
        requireUser(auth);
        return approval != null;
    }

    public record ApprovalCapabilities(boolean canApprove, boolean canReject,
                                       String approveUnavailableReason, String rejectUnavailableReason) {
        public static ApprovalCapabilities unavailable(String reason) {
            return new ApprovalCapabilities(false, false, reason, reason);
        }
    }

    /** Advisory response metadata only; POST and dispatch retain their authoritative checks. */
    public ApprovalCapabilities approvalCapabilities(Authentication auth, WorkflowApproval approval) {
        return approvalCapabilities(auth, approval, null);
    }

    public ApprovalCapabilities approvalCapabilities(Authentication auth, WorkflowApproval approval,
                                                     java.util.Map<String, WorkflowRun> preloadedRuns) {
        try {
            Long actor = requireUser(auth);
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

    public void requireApprovalContentAccess(Authentication auth, WorkflowApproval approval) {
        requireApprovalAdmin(auth, approval);
    }
}
