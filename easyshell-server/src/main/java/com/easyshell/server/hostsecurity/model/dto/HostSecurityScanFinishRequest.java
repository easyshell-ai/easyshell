package com.easyshell.server.hostsecurity.model.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/** Explicit investigation end. Only COMPLETED and CANCELLED are accepted by the service. */
@Data
public class HostSecurityScanFinishRequest {

    @NotBlank(message = "status is required")
    private String status;
}
