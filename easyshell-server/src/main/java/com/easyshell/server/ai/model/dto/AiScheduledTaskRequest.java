package com.easyshell.server.ai.model.dto;

import com.easyshell.server.common.time.ScheduleCalendar.Overlap;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.IOException;

@Data
public class AiScheduledTaskRequest {

    @JsonSetter(nulls = Nulls.FAIL)
    @JsonDeserialize(using = VersionDeserializer.class)
    private Integer definitionVersion;

    public record Run(@JsonSetter(nulls = Nulls.FAIL)
                      @JsonDeserialize(using = VersionDeserializer.class) Integer definitionVersion) {}

    /** A fractional or empty value must never become a matching version or an omitted guard. */
    public static class VersionDeserializer extends JsonDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Integer.class, "Expected integer definitionVersion");
            }
            return parser.getIntValue();
        }
    }

    @NotBlank(message = "名称不能为空")
    private String name;

    private String description;

    @NotBlank(message = "任务类型不能为空")
    private String taskType;

    @NotBlank(message = "Cron 表达式不能为空")
    private String cronExpression;

    @NotBlank(message = "目标类型不能为空")
    private String targetType;

    @NotBlank(message = "目标 ID 不能为空")
    @Size(max = 4096)
    private String targetIds;

    private String scriptTemplate;

    private String aiPrompt;
    private String provider;
    private String model;
    private String reasoningEffort;

    private Boolean enabled;

    private String notifyStrategy;

    private String notifyChannels;

    private String notifyAiPrompt;
    private String timeZone;
    private Overlap overlapPolicy;
    private Long executionUserId;

    /** Optional H-3 typed policy for taskType=SECURITY_SCAN; ignored by legacy SCRIPT plans. */
    private String securityPolicyJson;
}
