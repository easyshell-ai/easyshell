package com.easyshell.server.hostsecurity.model.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/** H-1 admission request. Target generations are resolved by the server, never supplied here. */
@Data
public class HostSecurityScanCreateRequest {

    @Size(max = 64, message = "aiSessionId is too long")
    private String aiSessionId;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean createSession;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Size(max = 128, message = "sessionTitle is too long")
    private String sessionTitle;

    // Do not let JSON coercion turn a number or string into a request to create a transcript.
    @JsonSetter
    public void setCreateSession(Object value) {
        if (!(value instanceof Boolean flag)) throw new IllegalArgumentException("createSession must be a boolean");
        createSession = flag;
    }

    @JsonSetter
    public void setSessionTitle(Object value) {
        if (!(value instanceof String title)) throw new IllegalArgumentException("sessionTitle must be a string");
        sessionTitle = title;
    }

    @JsonIgnore
    @AssertTrue(message = "Provide either aiSessionId or createSession:true with an optional sessionTitle")
    public boolean isSessionSelectionValid() {
        if (createSession == null) return aiSessionId != null && !aiSessionId.isBlank() && sessionTitle == null;
        return createSession && aiSessionId == null
                && (sessionTitle == null || !sessionTitle.isBlank() && sessionTitle.length() <= 128);
    }

    @NotBlank(message = "objective is required")
    @Size(max = 2000, message = "objective is too long")
    private String objective;

    @Size(max = 2000, message = "scope is too long")
    private String scope;

    /** Omitted to use the workspace default Agent. */
    @Size(max = 64)
    private String agentKey;

    private String provider;
    private String model;
    private String reasoningEffort;

    @Valid
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private AutoApprove autoApprove;

    /** A new investigation has no client-selected policy scope or previous policy version. */
    public record AutoApprove(@NotBlank @Size(max = 16) String mode,
                              @NotNull @Size(max = 3) List<@NotBlank @Size(max = 16) String> levels) {
        public AutoApprove {
            if (levels != null) levels = List.copyOf(levels).stream().distinct().sorted().toList();
        }

        @JsonAnySetter
        public void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unsupported investigation approval field");
        }
    }

    @NotEmpty(message = "targetAgentIds is required")
    @Size(max = 50, message = "at most 50 targets are allowed")
    private List<@NotBlank @Size(max = 64) String> targetAgentIds;
}
