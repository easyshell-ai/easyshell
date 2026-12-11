package com.easyshell.server.model.dto;

import lombok.Data;

/**
 * Publish request (§6.1, POST /api/v1/workflow/{id}/publish).
 *
 * <p>Bind publication to the prevalidated draft token. Older clients that omit the token receive a conflict.</p>
 */
@Data
public class WorkflowPublishRequest {

    private String changelog;
    private Long draftId;
    private Integer baseVersion;
    private String definitionSha256;
}
