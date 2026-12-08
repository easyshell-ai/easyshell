package com.easyshell.server.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

@Data
public class ScriptRequest {

    @NotBlank(message = "name is required")
    private String name;

    private String description;

    @NotBlank(message = "content is required")
    private String content;

    private String scriptType = "shell";
    private Boolean isPublic = true;

    // Omitted by older clients. An explicit empty list clears the labels.
    @Size(max = 32)
    private List<@NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9_-]{0,31}") String> supportedOS;
}
