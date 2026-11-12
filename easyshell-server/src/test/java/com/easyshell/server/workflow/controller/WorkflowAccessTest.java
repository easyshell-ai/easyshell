package com.easyshell.server.workflow.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowAccessTest {
    private final WorkflowRepository workflows = mock(WorkflowRepository.class);
    private final WorkflowRunRepository runs = mock(WorkflowRunRepository.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private WorkflowAccess access;

    @BeforeEach void setup() {
        access = new WorkflowAccess(workflows, runs, mock(AuditLogService.class));
        ReflectionTestUtils.setField(access, "users", users);
    }

    private Authentication auth(long id, String role) {
        return new UsernamePasswordAuthenticationToken(id, null, List.of(new SimpleGrantedAuthority(role)));
    }

    @ParameterizedTest @ValueSource(strings = {"ROLE_USER", "ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN"})
    void everyActiveAccountReadsAndControlsOthersHistory(String role) {
        Workflow workflow = new Workflow(); workflow.setId(1L); workflow.setCreatedBy(42L);
        WorkflowRun run = new WorkflowRun(); run.setId("run"); run.setWorkflowId(1L); run.setStartedBy(42L);
        when(workflows.findById(1L)).thenReturn(Optional.of(workflow));
        when(runs.findById("run")).thenReturn(Optional.of(run));
        assertThat(access.requireWorkflowOwner(1L, auth(99L, role))).isSameAs(workflow);
        assertThat(access.requireRunAccess("run", auth(99L, role))).isSameAs(run);
        assertThat(access.requireRunControl("run", auth(99L, role))).isSameAs(run);
        verify(users, times(3)).requireActive(99L);
    }

    @Test void missingWorkflowDoesNotHideExistingRun() {
        WorkflowRun run = new WorkflowRun(); run.setId("old"); run.setWorkflowId(88L);
        when(runs.findById("old")).thenReturn(Optional.of(run));
        assertThat(access.requireRunAccess("old", auth(99L, "ROLE_USER"))).isSameAs(run);
        verifyNoInteractions(workflows);
    }

    @Test void absentResourcesStillReturn404() {
        assertThatThrownBy(() -> access.requireWorkflowOwner(1L, auth(99L, "ROLE_USER")))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThatThrownBy(() -> access.requireRunAccess("missing", auth(99L, "ROLE_USER")))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }

    @Test void unauthenticatedNonUserAndInactiveAccountsAreDeniedBeforeResourceLookup() {
        assertThatThrownBy(() -> access.requireUser(null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireUser(new UsernamePasswordAuthenticationToken(99L, null)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireUser(new UsernamePasswordAuthenticationToken("agent", null, List.of())))
                .isInstanceOf(BusinessException.class);
        doThrow(new BusinessException(403, "inactive")).when(users).requireActive(99L);
        assertThatThrownBy(() -> access.requireRunAccess("run", auth(99L, "ROLE_USER")))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(workflows, runs);
    }

    @Test void businessApprovalIgnoresLegacyApproverRoleButScriptConfirmationRequiresExecutionAccount() {
        WorkflowApproval approval = new WorkflowApproval(); approval.setNodeType("approval");
        approval.setApproverRole("SUPER_ADMIN"); approval.setRunId("run");
        access.requireApprovalAdmin(auth(99L, "ROLE_USER"), approval);
        assertThat(access.canViewApproval(auth(99L, "ROLE_USER"), approval)).isTrue();
        approval.setNodeType("script-exec");
        WorkflowRun run = new WorkflowRun(); run.setStartedBy(42L);
        when(runs.findById("run")).thenReturn(Optional.of(run));
        assertThat(access.canViewApproval(auth(99L, "ROLE_USER"), approval)).isTrue();
        assertThat(access.canControlApproval(auth(99L, "ROLE_USER"), approval)).isFalse();
        assertThatThrownBy(() -> access.requireApprovalContentAccess(auth(99L, "ROLE_USER"), approval))
                .isInstanceOf(BusinessException.class);
        access.requireApprovalContentAccess(auth(42L, "ROLE_USER"), approval);
    }
}
