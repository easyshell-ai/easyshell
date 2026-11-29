package com.easyshell.server.workflow.service;

import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Immutable execution snapshot validation, independent of permission to read historical records. */
@Service
public class WorkflowExecutionDefinitionService {
    private final WorkflowVersionRepository versions;
    private final ObjectMapper mapper;

    public WorkflowExecutionDefinitionService(WorkflowVersionRepository versions, ObjectMapper mapper) {
        this.versions = versions;
        this.mapper = mapper;
    }

    public WorkflowDefinition load(WorkflowRun run) {
        try {
            var version = versions.findById(run.getVersionId()).orElseThrow();
            if (!Boolean.TRUE.equals(version.getIsValid())
                    || !version.getWorkflowId().equals(run.getWorkflowId())
                    || !version.getVersion().equals(run.getVersionNo())
                    || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                            version.getDefinitionJson().getBytes(StandardCharsets.UTF_8)))
                            .equals(version.getDefinitionSha256())) throw new IllegalArgumentException();
            return mapper.readerFor(WorkflowDefinition.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(version.getDefinitionJson());
        } catch (Exception invalid) {
            throw new NodeFailedException("WORKFLOW_VERSION_INVALID", "固定发布版本缺失或完整性校验失败");
        }
    }
}
