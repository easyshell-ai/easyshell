package com.easyshell.server.hostsecurity.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * Material request for a linked script source. Fetching only prepares editable content: it
 * never creates a version, dispatches a task or executes anything on the host.
 */
@Data
public class HostSecurityScriptFetchRequest {

    @NotBlank(message = "url is required")
    @Size(max = 4096, message = "url is too long")
    private String url;
}
