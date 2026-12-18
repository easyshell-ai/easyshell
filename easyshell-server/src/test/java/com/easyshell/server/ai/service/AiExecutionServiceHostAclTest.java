package com.easyshell.server.ai.service;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

class AiExecutionServiceHostAclTest {
    @Test
    void approvalDelegatesToPersonalConfirmationWithoutBorrowingApplicantIdentity() {
        TaskService tasks = mock(TaskService.class);
        TaskRepository repository = mock(TaskRepository.class);
        AuditLogService audit = mock(AuditLogService.class);
        AiExecutionService service = new AiExecutionService(mock(CommandRiskEngine.class), tasks, repository, audit, mock(SessionApprovalQuery.class));
        service.approveExecution("pending", 20L);
        verify(tasks).confirmExecution("pending", 20L);
        verifyNoInteractions(repository, audit);
    }
}
