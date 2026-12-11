package com.easyshell.server.model.vo;

import com.easyshell.server.model.entity.WorkflowVersion;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * Full version content (§6.1): GET /{id}/versions/{versionId}, PUT /{id}/versions/draft,
 * and the {@code draft} field in GET /{id}.
 *
 * <p>Keep the version summary fields and {@code definition} at the same level.
 * The editor reads {@code definition}, {@code baseVersion}, and {@code version}
 * from one object. This shape follows {@code WorkflowVersionVO}, shared by list,
 * save, and publish, and defines the frontend's WorkflowVersionDetail contract.</p>
 *
 * <p>Return definition as {@code JsonNode} without remapping it. The server
 * schema already rejected unknown fields when it accepted the definition.</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class WorkflowVersionDetailVO extends WorkflowVersionVO {

    private JsonNode definition;

    public static WorkflowVersionDetailVO from(WorkflowVersion version, JsonNode definition) {
        WorkflowVersionDetailVO vo = new WorkflowVersionDetailVO();
        vo.setId(version.getId());
        vo.setVersion(version.getVersion());
        vo.setBaseVersion(version.getBaseVersion());
        vo.setIsValid(version.getIsValid());
        vo.setEstimatedRisk(version.getEstimatedRisk());
        vo.setChangelog(version.getChangelog());
        vo.setDefinitionSha256(version.getDefinitionSha256());
        vo.setPublishedAt(version.getPublishedAt());
        vo.setPublishedBy(version.getPublishedBy());
        vo.setCreatedAt(version.getCreatedAt());
        vo.setDefinition(definition);
        return vo;
    }
}
