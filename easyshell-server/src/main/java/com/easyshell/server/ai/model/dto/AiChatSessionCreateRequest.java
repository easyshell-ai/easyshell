package com.easyshell.server.ai.model.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/** Creates an empty conversation shell before an AI-assisted workflow starts. */
@Data
public class AiChatSessionCreateRequest {

    @Size(max = 128, message = "Session title is too long")
    private String title;

    /** Real cluster id for a project workspace; null means global. */
    private Long workspaceClusterId;
}
