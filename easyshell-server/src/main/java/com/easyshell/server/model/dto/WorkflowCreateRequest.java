package com.easyshell.server.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * Create a workflow draft (§6.1, POST /api/v1/workflow).
 *
 * <p>As in TaskController.create, obtain created_by from the current user and never accept it from the request body.</p>
 */
@Data
public class WorkflowCreateRequest {

    @NotBlank
    @Size(max = 128)
    private String name;

    @Size(max = 512)
    private String description;

    @Size(max = 50)
    private String category;

    /** private (default) or public. */
    @Size(max = 16)
    private String visibility;
}
