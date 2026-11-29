package com.easyshell.server.workflow.service;

import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.workflow.WorkflowTestUsers;
import com.easyshell.server.workflow.engine.NodeFailedException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowExecutionDefinitionServiceTest {
    @Test void defaultProductEnablesExactConfirmationAndDurableWaitsWithoutUnknownReplay() {
        var defaults = new com.easyshell.server.workflow.properties.WorkflowProperties();
        assertThat(defaults.getApproval().isDispatchEnabled()).isTrue();
        assertThat(defaults.getEngine().isDurableResumeEnabled()).isTrue();
        assertThat(defaults.getEngine().isAutomaticRecoveryEnabled()).isFalse();
    }
    @ParameterizedTest @ValueSource(strings = {"workflow", "number", "hash", "unpublished", "missing"})
    void alteredExecutionSnapshotFailsClosed(String damage) {
        var versions = mock(WorkflowVersionRepository.class);
        var service = new WorkflowExecutionDefinitionService(versions, new ObjectMapper());
        var version = version(); var run = run();
        switch (damage) {
            case "workflow" -> version.setWorkflowId(99L);
            case "number" -> version.setVersion(2);
            case "hash" -> version.setDefinitionSha256("a".repeat(64));
            case "unpublished" -> version.setIsValid(false);
        }
        when(versions.findById(1L)).thenReturn("missing".equals(damage) ? Optional.empty() : Optional.of(version));
        assertThatThrownBy(() -> service.load(run)).isInstanceOf(NodeFailedException.class)
                .hasMessageContaining("固定发布版本");
    }

    @Test void laterVersionsMayChangeStrictSchemaWhileOldRunLoadsItsFrozenVersion() {
        var versions = mock(WorkflowVersionRepository.class);
        var old = version();
        when(versions.findById(1L)).thenReturn(Optional.of(old));
        var service = new WorkflowExecutionDefinitionService(versions, new ObjectMapper());
        assertThat(service.load(run()).nodeByKey("ai").configString("jsonSchema")).contains("object");
        verify(versions).findById(1L);
        verifyNoMoreInteractions(versions);
    }

    private WorkflowRun run() {
        var run = new WorkflowRun(); run.setVersionId(1L); run.setWorkflowId(7L); run.setVersionNo(1); return run;
    }
    private WorkflowVersion version() {
        String json = "{\"nodes\":[{\"key\":\"ai\",\"type\":\"llm\",\"config\":{\"outputMode\":\"json_schema_v1\",\"jsonSchema\":\"{\\\"type\\\":\\\"object\\\"}\"}}],\"edges\":[]}";
        var v = new WorkflowVersion(); v.setId(1L); v.setWorkflowId(7L); v.setVersion(1); v.setIsValid(true);
        v.setDefinitionJson(json); v.setDefinitionSha256(WorkflowTestUsers.sha256(json)); return v;
    }
}
