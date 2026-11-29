package com.easyshell.server.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** One-file transfer between two managed hosts. */
@Data
public class FileTransferRequest {

    @NotBlank(message = "Source agent is required")
    private String sourceAgentId;

    @NotBlank(message = "Target agent is required")
    private String targetAgentId;

    @NotBlank(message = "Source path is required")
    @Size(max = 4096, message = "Source path is too long")
    private String sourcePath;

    @NotBlank(message = "Target directory is required")
    @Size(max = 4096, message = "Target path is too long")
    private String targetPath;

    /** rename | skip | overwrite */
    @NotBlank(message = "Conflict policy is required")
    private String conflictPolicy;

    /** Create the target directory (MkdirAll) before transferring. */
    private Boolean createTargetDir;
}
