package com.easyshell.server.ai.model.vo;

import com.easyshell.server.common.time.ScheduleCalendar.Overlap;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;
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
    private String provider;
    private String model;
    private String reasoningEffort;
    private Boolean enabled;
    private LocalDateTime lastRunAt;
    private Instant nextRunAt;
    private Long nextRunAtEpochMs;
    private String timeZone;
    private Overlap overlapPolicy;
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
