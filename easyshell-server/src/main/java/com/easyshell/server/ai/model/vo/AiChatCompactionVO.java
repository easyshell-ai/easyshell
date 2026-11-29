package com.easyshell.server.ai.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Status projection for one context-compaction checkpoint. The summary is never written to
 * logs or audit detail; callers may display it only to an authorized session reader.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiChatCompactionVO {
    private Long id;
    private String sessionId;
    private String status;
    private String reason;
    private String summary;
    private Long keepFromMessageId;
    private Long coveredToMessageId;
    private String provider;
    private String model;
    private Integer tokensBefore;
    private Integer tokensAfter;
    private String error;
    private String createdAt;
    private String updatedAt;
}
