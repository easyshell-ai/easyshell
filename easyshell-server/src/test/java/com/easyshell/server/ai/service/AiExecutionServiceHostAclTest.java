package com.easyshell.server.ai.service;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiExecutionServiceHostAclTest {
    @Test
    void approvalDelegatesToPersonalConfirmationWithoutBorrowingApplicantIdentity() {
        TaskService tasks = mock(TaskService.class);
        TaskRepository repository = mock(TaskRepository.class);
        AuditLogService audit = mock(AuditLogService.class);
        AiExecutionService service = new AiExecutionService(mock(CommandRiskEngine.class), tasks, repository, audit, new ObjectMapper());
        service.approveExecution("pending", 20L);
        verify(tasks).confirmExecution("pending", 20L);
        verifyNoInteractions(repository, audit);
    }
}
