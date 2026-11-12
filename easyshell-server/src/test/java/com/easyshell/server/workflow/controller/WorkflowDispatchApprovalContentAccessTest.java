package com.easyshell.server.workflow.controller;

import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowDispatchApprovalContentAccessTest {
    @Test void historyReadDoesNotAuthorizeSomeoneElsesScriptConfirmation() {
        var runs = mock(WorkflowRunRepository.class);
        var access = new WorkflowAccess(mock(WorkflowRepository.class), runs, mock(AuditLogService.class));
        ReflectionTestUtils.setField(access, "users", mock(LiteUserAccess.class));
        var auth = new UsernamePasswordAuthenticationToken(4L, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        var approval = new WorkflowApproval(); approval.setRunId("run"); approval.setNodeType("script-exec");
        var run = new WorkflowRun(); run.setStartedBy(9L);
        when(runs.findById("run")).thenReturn(Optional.of(run));
        assertThat(access.canViewApproval(auth, approval)).isTrue();
        assertThat(access.canControlApproval(auth, approval)).isFalse();
        assertThatThrownBy(() -> access.requireApprovalContentAccess(auth, approval))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        run.setStartedBy(4L);
        access.requireApprovalContentAccess(auth, approval);
    }
}
