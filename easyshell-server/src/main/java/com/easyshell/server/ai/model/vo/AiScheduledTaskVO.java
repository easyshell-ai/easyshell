package com.easyshell.server.ai.model.vo;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class AiScheduledTaskVO {

    private Long id;
    private String name;
    private String description;
    private String taskType;
    private String cronExpression;
    private String targetType;
    private String targetIds;
    private String scriptTemplate;
    private String aiPrompt;
    private Boolean enabled;
    private LocalDateTime lastRunAt;
    private LocalDateTime nextRunAt;
    private String timeZone;
    private Long createdBy;
    private Long executionUserId;
    private boolean creatorReviewRequired;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private String notifyStrategy;
    private String notifyChannels;
    private String notifyAiPrompt;
    private String securityPolicyJson;
    private Integer definitionVersion;
}
