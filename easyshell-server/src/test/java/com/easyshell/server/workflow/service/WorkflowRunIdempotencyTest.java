package com.easyshell.server.workflow.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.repository.*;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.engine.WorkflowEngine;
import com.easyshell.server.workflow.engine.WorkflowRunAdmission;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class WorkflowRunIdempotencyTest {
    @Test
    void replayRequiresSameWorkflowVersionAndInputAndNeverSubmitsAnotherDrive() {
        WorkflowRepository workflows = mock(WorkflowRepository.class);
        WorkflowVersionRepository versions = mock(WorkflowVersionRepository.class);
        WorkflowRunRepository runs = mock(WorkflowRunRepository.class);
        WorkflowVersion version = new WorkflowVersion();
        version.setIsValid(true);
        version.setVersion(1);
        version.setDefinitionJson("{\"nodes\":[],\"edges\":[]}");
        when(workflows.findById(any())).thenReturn(Optional.of(new Workflow()));
        when(versions.findByIdAndWorkflowId(any(), any())).thenReturn(Optional.of(version));
        WorkflowRun first = new WorkflowRun();
        first.setWorkflowId(1L);
        first.setVersionId(2L);
        first.setInputJson("{}");
        when(runs.findByStartedByAndIdempotencyKey(42L, "key")).thenReturn(Optional.of(first));
        WorkflowProperties properties = new WorkflowProperties();
        properties.getEngine().setMinTriggerIntervalSec(0);
        var admission = mock(WorkflowRunAdmission.class);
        when(admission.serialized(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        var engine = mock(WorkflowEngine.class);
        WorkflowRunService service = new WorkflowRunService(workflows, versions, runs, engine,
                mock(AuditLogService.class), properties, new ObjectMapper(), admission);
        ReflectionTestUtils.setField(service, "provenanceService", mock(WorkflowRunProvenanceService.class));
        com.easyshell.server.workflow.WorkflowTestUsers.active(service);

        assertThat(service.startRun(1L, 2L, Map.of(), 42L, "key", "manual")).isSameAs(first);
        assertThatThrownBy(() -> service.startRun(3L, 2L, Map.of(), 42L, "key", "manual"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("IDEMPOTENCY_CONFLICT");
        assertThatThrownBy(() -> service.startRun(1L, 3L, Map.of(), 42L, "key", "manual"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("IDEMPOTENCY_CONFLICT");

        verify(runs, never()).saveAndFlush(any());
        verifyNoInteractions(engine);
    }
}
