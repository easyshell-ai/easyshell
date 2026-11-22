package com.easyshell.server.hostsecurity.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDateTime;

/** User-owned disposition transition. Reason, actor and expected version are mandatory. */
@Data
public class HostSecurityFindingDispositionRequest {

    @NotBlank(message = "disposition is required")
    private String disposition;

    @NotBlank(message = "reason is required")
    @Size(max = 2000, message = "reason is too long")
    private String reason;

    @NotNull(message = "expectedVersion is required")
    private Long expectedVersion;

    /** Only meaningful for ACCEPTED; ignored/rejected for other dispositions. */
    private LocalDateTime acceptedUntil;
}
