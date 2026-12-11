package com.easyshell.server.model.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * Update workflow metadata (§6.1, PUT /api/v1/workflow/{id}).
 *
 * <p>Change only name, description, category, and visibility. Edit definitions through the version endpoints so {@code workflow_version} remains an immutable fingerprint record (§5.2 and §7.2.1).</p>
 */
@Data
public class WorkflowUpdateRequest {

    @Size(max = 128)
    private String name;

    @Size(max = 512)
    private String description;

    @Size(max = 50)
    private String category;

    /** private / public */
    @Size(max = 16)
    private String visibility;
}
