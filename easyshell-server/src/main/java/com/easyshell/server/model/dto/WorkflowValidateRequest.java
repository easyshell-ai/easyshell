package com.easyshell.server.model.dto;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

/**
 * Validation request (§6.1, POST /api/v1/workflow/{id}/validate).
 *
 * <p>Use {@link JsonNode} for definition for the same reason as {@link WorkflowDraftSaveRequest}.</p>
 */
@Data
public class WorkflowValidateRequest {

    private JsonNode definition;
}
