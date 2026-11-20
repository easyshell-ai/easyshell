package com.easyshell.server.workflow.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowAccessTest {
    private final WorkflowRepository workflows = mock(WorkflowRepository.class);
    private final WorkflowRunRepository runs = mock(WorkflowRunRepository.class);
    private WorkflowAccess access;
    private final com.easyshell.server.workflow.service.WorkflowDispatchApprovalAccessService dispatch = mock(com.easyshell.server.workflow.service.WorkflowDispatchApprovalAccessService.class);

    @BeforeEach void setup() {
        access = new WorkflowAccess(workflows, runs, mock(AuditLogService.class));
        ReflectionTestUtils.setField(access, "dispatchApprovals", dispatch);
    }

    private ActiveUser user(long id) {
        return new ActiveUser(id, "user-" + id);
    }

    @ParameterizedTest @ValueSource(strings = {"ROLE_USER", "ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN"})
    void everyActiveAccountReadsAndControlsOthersHistory(String role) {
        Workflow workflow = new Workflow(); workflow.setId(1L); workflow.setCreatedBy(42L);
        WorkflowRun run = new WorkflowRun(); run.setId("run"); run.setWorkflowId(1L); run.setStartedBy(42L);
        when(workflows.findById(1L)).thenReturn(Optional.of(workflow));
        when(runs.findById("run")).thenReturn(Optional.of(run));
        assertThat(access.requireWorkflowOwner(1L, user(99L))).isSameAs(workflow);
        assertThat(access.requireRunAccess("run", user(99L))).isSameAs(run);
        assertThat(access.requireRunControl("run", user(99L))).isSameAs(run);
    }

    @Test void missingWorkflowDoesNotHideExistingRun() {
        WorkflowRun run = new WorkflowRun(); run.setId("old"); run.setWorkflowId(88L);
        when(runs.findById("old")).thenReturn(Optional.of(run));
        assertThat(access.requireRunAccess("old", user(99L))).isSameAs(run);
        verifyNoInteractions(workflows);
    }

    @Test void absentResourcesStillReturn404() {
        assertThatThrownBy(() -> access.requireWorkflowOwner(1L, user(99L)))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThatThrownBy(() -> access.requireRunAccess("missing", user(99L)))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }

    @Test void missingResolvedUserIsRejectedBeforeResourceLookup() {
        assertThatThrownBy(() -> access.requireRunAccess("run", null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(401));
        verifyNoInteractions(workflows, runs);
    }

    @Test void businessApprovalIgnoresLegacyApproverRoleButScriptConfirmationRequiresExecutionAccount() {
        WorkflowApproval approval = new WorkflowApproval(); approval.setNodeType("approval");
        approval.setApproverRole("SUPER_ADMIN"); approval.setRunId("run");
        access.requireApprovalAdmin(user(99L), approval);
        assertThat(access.canViewApproval(user(99L), approval)).isTrue();
        approval.setNodeType("script-exec");
        WorkflowRun run = new WorkflowRun(); run.setStartedBy(42L);
        when(runs.findById("run")).thenReturn(Optional.of(run));
        assertThat(access.canViewApproval(user(99L), approval)).isTrue();
        assertThat(access.canControlApproval(user(99L), approval)).isFalse();
        assertThatThrownBy(() -> access.requireApprovalContentAccess(user(99L), approval))
                .isInstanceOf(BusinessException.class);
        access.requireApprovalContentAccess(user(42L), approval);
    }

    @Test void capabilitiesSeparateVisibilityAccountLifecycleAndIntent() {
        WorkflowRun run = new WorkflowRun(); run.setId("run"); run.setStartedBy(42L);
        run.setStatus("waiting"); run.setCancelRequested(false);
        when(runs.findById("run")).thenReturn(Optional.of(run));
        WorkflowApproval approval = new WorkflowApproval(); approval.setRunId("run");
        approval.setStatus("pending"); approval.setExpiresAt(java.time.LocalDateTime.now().plusMinutes(5));
        approval.setNodeType("approval");
        assertThat(access.approvalCapabilities(user(99L), approval).canApprove()).isTrue();
        approval.setNodeType("script-exec");
        var other = access.approvalCapabilities(user(99L), approval);
        assertThat(other.canApprove()).isFalse(); assertThat(other.canReject()).isFalse();
        assertThat(other.approveUnavailableReason()).isEqualTo("CONFIRMATION_ACCOUNT_MISMATCH");
        var invalid = access.approvalCapabilities(user(42L), approval);
        assertThat(invalid.canApprove()).isFalse(); assertThat(invalid.canReject()).isTrue();
        when(dispatch.canConfirm(42L, approval)).thenReturn(true);
        assertThat(access.approvalCapabilities(user(42L), approval).canApprove()).isTrue();
        run.setCancelRequested(true);
        assertThat(access.approvalCapabilities(user(42L), approval).canReject()).isFalse();
        run.setCancelRequested(false); approval.setStatus("approved");
        assertThat(access.approvalCapabilities(user(42L), approval).canApprove()).isFalse();
        approval.setStatus("pending"); approval.setExpiresAt(java.time.LocalDateTime.now().minusSeconds(1));
        assertThat(access.approvalCapabilities(user(42L), approval).canReject()).isFalse();
        when(runs.findById("run")).thenThrow(new IllegalStateException("unavailable"));
        approval.setExpiresAt(java.time.LocalDateTime.now().plusMinutes(5));
        var unavailable = access.approvalCapabilities(user(42L), approval);
        assertThat(unavailable.canApprove()).isFalse(); assertThat(unavailable.canReject()).isFalse();
    }
}
