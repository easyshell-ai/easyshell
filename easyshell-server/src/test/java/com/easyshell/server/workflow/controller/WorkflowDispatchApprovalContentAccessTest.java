package com.easyshell.server.workflow.controller;

import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowDispatchApprovalContentAccessTest {
    @Test void historyReadDoesNotAuthorizeSomeoneElsesScriptConfirmation() {
        var runs = mock(WorkflowRunRepository.class);
        var access = new WorkflowAccess(mock(WorkflowRepository.class), runs, mock(AuditLogService.class));
        var user = new ActiveUser(4L, "user-4");
        var approval = new WorkflowApproval(); approval.setRunId("run"); approval.setNodeType("script-exec");
        var run = new WorkflowRun(); run.setStartedBy(9L);
        when(runs.findById("run")).thenReturn(Optional.of(run));
        assertThat(access.canViewApproval(user, approval)).isTrue();
        assertThat(access.canControlApproval(user, approval)).isFalse();
        assertThatThrownBy(() -> access.requireApprovalContentAccess(user, approval))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        run.setStartedBy(4L);
        access.requireApprovalContentAccess(user, approval);
    }
}
