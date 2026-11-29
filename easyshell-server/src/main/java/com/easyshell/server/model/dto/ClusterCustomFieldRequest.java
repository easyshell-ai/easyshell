package com.easyshell.server.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/** One cluster custom field definition. A null id creates a new field. */
@Data
public class ClusterCustomFieldRequest {

    private Long id;

    @NotBlank(message = "label is required")
    @Size(max = 64, message = "label is too long")
    private String label;

    @NotBlank(message = "type is required")
    private String type;

    @Size(max = 50, message = "too many options")
    private List<String> options;

    private Boolean required;

    private Integer sortOrder;
}
