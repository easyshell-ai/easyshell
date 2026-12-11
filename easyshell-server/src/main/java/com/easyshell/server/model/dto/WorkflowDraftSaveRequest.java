package com.easyshell.server.model.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * Save a draft (§6.1, PUT /api/v1/workflow/{id}/versions/draft).
 *
 * <p>For optimistic locking, {@code baseVersion} is the token read when the client
 * loaded the draft ({@code workflow_version.base_version}). If the conditional
 * update affects no rows, return 409 VERSION_CONFLICT. {@link #onConflict}
 * accepts reject (default), overwrite, or copy. To discard changes and reload,
 * the frontend fetches the draft again.</p>
 *
 * <p>Represent definition as {@link JsonNode} rather than binding it directly to
 * {@code WorkflowDefinition}. The authoritative server schema rejects unknown
 * fields; return 400 WORKFLOW_PARAM_INVALID rather than a Jackson-driven 500.</p>
 */
@Data
public class WorkflowDraftSaveRequest {

    private JsonNode definition;

    @Size(max = 512)
    private String changelog;

    /** Target draft snapshot already loaded or confirmed. All three fields are required for updates. */
    private Long draftId;

    private Integer baseVersion;

    private String definitionSha256;

    /** Create the first draft only after confirming none exists. Set this explicitly to true and baseVersion to zero. */
    private Boolean expectedAbsent;

    /** reject (default), overwrite, or copy. */
    private String onConflict;
}
