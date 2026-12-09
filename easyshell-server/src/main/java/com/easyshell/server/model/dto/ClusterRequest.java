package com.easyshell.server.model.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

@Data
public class ClusterRequest {

    @NotBlank(message = "name is required")
    private String name;

    private String description;

    /** Omit to preserve existing appearance; an object with null fields restores defaults. */
    private InventoryAppearance appearance;

    /** Null preserves existing definitions on update; an empty list removes them all. */
    @Valid
    @Size(max = 30, message = "too many custom fields")
    private List<ClusterCustomFieldRequest> customFields;
}
