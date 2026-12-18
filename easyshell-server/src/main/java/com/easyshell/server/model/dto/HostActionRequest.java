package com.easyshell.server.model.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** User request for one host lifecycle action. Confirm is mandatory for every action. */
@Data
public class HostActionRequest {

    @NotBlank
    @Size(max = 24)
    private String action;

    private Boolean confirm;

    @NotNull
    @Positive
    @JsonDeserialize(using = GenerationDeserializer.class)
    private Long expectedGeneration;

    private Boolean force;

    /** Optional operator note. Stored for display; never written to audit or logs. */
    @Size(max = 512)
    private String reason;
}
