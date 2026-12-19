package com.easyshell.server.hostsecurity.model.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import lombok.Data;

/**
 * Material request for a linked script source. Fetching only prepares editable content: it
 * never creates a version, dispatches a task or executes anything on the host.
 */
@Data
public class HostSecurityScriptFetchRequest {

    private String url;

    @JsonIgnore
    @AssertTrue(message = "WEB_FETCH_INVALID_URL")
    public boolean isValidUrl() {
        return url != null && url.length() <= 4096 && !url.isBlank();
    }
}
