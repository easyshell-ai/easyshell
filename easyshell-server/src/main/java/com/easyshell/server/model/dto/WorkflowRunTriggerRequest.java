package com.easyshell.server.model.dto;

import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Trigger a run (§6.1, POST /api/v1/workflow/{id}/runs, the only trigger route in MF-5).
 *
 * <p>N7-d permanently removed the duplicate {@code POST /runs} endpoint that took workflowId in the request body. It checked run access but lacked the workflow-level authorization required for triggering.</p>
 */
@Data
public class WorkflowRunTriggerRequest {

    /** Defaults to workflow.current_version_id. */
    private Long versionId;

    /** Run inputs are validated against definition.variables; unknown fields are rejected. */
    private Map<String, Object> input = new LinkedHashMap<>();

    /** Idempotency key: repeated triggers by the same user with the same key return the first run (§3.5, idempotency rule 1). */
    private String idempotencyKey;
}
