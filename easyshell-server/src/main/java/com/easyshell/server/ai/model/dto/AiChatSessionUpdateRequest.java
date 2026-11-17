package com.easyshell.server.ai.model.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class AiChatSessionUpdateRequest {
    @Size(max = 128)
    private String title;
    private Boolean archived;
}
