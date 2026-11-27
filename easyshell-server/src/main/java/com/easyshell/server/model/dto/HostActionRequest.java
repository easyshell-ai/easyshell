package com.easyshell.server.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** User request for one host lifecycle action. Confirm is mandatory for every action. */
@Data
public class HostActionRequest {

    @NotBlank
    @Size(max = 24)
    private String action;

    private Boolean confirm;

    private Boolean force;

    /** Optional operator note. Stored for display; never written to audit or logs. */
    @Size(max = 512)
    private String reason;
}
