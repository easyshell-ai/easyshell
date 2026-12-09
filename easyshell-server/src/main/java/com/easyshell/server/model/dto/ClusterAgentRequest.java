package com.easyshell.server.model.dto;

import jakarta.validation.constraints.NotEmpty;
import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class ClusterAgentRequest {

    @NotEmpty(message = "agentIds is required")
    private List<String> agentIds;

    /** Field id (as a string) to a text, single option, or list of multi options. */
    private Map<String, Object> fieldValues;

    /** Optional identity fence for an add confirmed from a host preview. */
    private Map<String, Long> expectedGenerations;
}
