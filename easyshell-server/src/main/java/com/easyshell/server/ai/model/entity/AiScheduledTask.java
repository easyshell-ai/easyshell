package com.easyshell.server.ai.model.entity;

import com.easyshell.server.model.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "ai_scheduled_task")
public class AiScheduledTask extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(length = 512)
    private String description;

    /**
     * Script template type (inspect, detect, custom, ...) or the H-3 typed plan kind
     * {@code SECURITY_SCAN}. Existing rows keep their old script meanings and are SCRIPT plans.
     */
    @Column(name = "task_type", nullable = false, length = 32)
    private String taskType;

    /** H-3 typed policy for {@link #SECURITY_SCAN}; null for every legacy SCRIPT plan. */
    @Lob
    @Column(name = "security_policy_json", columnDefinition = "MEDIUMTEXT")
    private String securityPolicyJson;

    /** Frozen into each security occurrence; incremented whenever the plan definition changes. */
    @Column(name = "definition_version", nullable = false)
    private Integer definitionVersion = 1;

    public static final String SECURITY_SCAN = "SECURITY_SCAN";

    public boolean isSecurityScan() {
        return SECURITY_SCAN.equalsIgnoreCase(taskType);
    }

    @Column(name = "cron_expression", nullable = false, length = 64)
    private String cronExpression;

    /**
     * agent, cluster, tag
     */
    @Column(name = "target_type", nullable = false, length = 32)
    private String targetType;

    /**
     * Comma-separated target IDs
     */
    @Column(name = "target_ids", nullable = false, length = 1024)
    private String targetIds;

    @Lob
    @Column(name = "script_template", columnDefinition = "TEXT")
    private String scriptTemplate;

    @Lob
    @Column(name = "ai_prompt", columnDefinition = "TEXT")
    private String aiPrompt;

    @Column(nullable = false)
    private Boolean enabled = true;

    @Column(name = "last_run_at")
    private LocalDateTime lastRunAt;

    @Column(name = "next_run_at")
    private LocalDateTime nextRunAt;

    /** Explicit IANA zone for cron evaluation and occurrence slots. */
    @Column(name = "time_zone", length = 64)
    private String timeZone = "Asia/Shanghai";

    @Column(name = "created_by")
    private Long createdBy;
    @Column(name = "execution_user_id")
    private Long executionUserId;

    public Long executionActor() { return createdBy; }

    public boolean requiresCreatorReview() {
        return executionUserId != null && !executionUserId.equals(createdBy);
    }

    /**
     * Notification policy: none, always, on_alert, on_failure, or ai_decide.
     */
    @Column(name = "notify_strategy", length = 32)
    private String notifyStrategy = "none";

    /**
     * Additional user prompt for the AI notification decision, used only with ai_decide.
     */
    @Lob
    @Column(name = "notify_ai_prompt", columnDefinition = "TEXT")
    private String notifyAiPrompt;

    /**
     * Comma-separated notification channels, such as "telegram,discord".
     */
    @Column(name = "notify_channels", length = 256)
    private String notifyChannels;
}
