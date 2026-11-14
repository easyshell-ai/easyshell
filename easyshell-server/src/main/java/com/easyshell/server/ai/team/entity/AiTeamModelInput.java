package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/** Immutable, nonsensitive model request snapshot. Never stores provider credentials. */
@Getter @Setter @NoArgsConstructor @Entity @Table(name="ai_team_model_input")
public class AiTeamModelInput {
    @Enumerated(EnumType.STRING) @Column(name="budget_mode",nullable=false,length=16,updatable=false) private com.easyshell.server.ai.team.model.TeamBudgetMode budgetMode = com.easyshell.server.ai.team.model.TeamBudgetMode.STRICT;
    @Enumerated(EnumType.STRING) @Column(name="input_count_status",nullable=false,length=16,updatable=false) private com.easyshell.server.ai.team.model.InputCountStatus inputCountStatus = com.easyshell.server.ai.team.model.InputCountStatus.COUNTED;
    @Enumerated(EnumType.STRING) @Column(name="model_phase",nullable=false,length=16,updatable=false) private TeamTypes.ModelPhase modelPhase = TeamTypes.ModelPhase.SINGLE;
    @Column(name="base_input_id",length=64,updatable=false) private String baseInputId;
    @Column(name="consultation_call_id",length=64,updatable=false) private String consultationCallId;
    @Column(name="source_planning_call_id",length=64,updatable=false) private String sourcePlanningCallId;
    @Column(name="source_decision_digest",length=64,updatable=false) private String sourceDecisionDigest;
    @Column(name="slot1_child_work_item_id",length=64,updatable=false) private String slot1ChildWorkItemId;
    @Column(name="slot1_consultation_call_id",length=64,updatable=false) private String slot1ConsultationCallId;
    @Column(name="slot1_expert_call_id",length=64,updatable=false) private String slot1ExpertCallId;
    @Column(name="slot1_reply_message_id",updatable=false) private Long slot1ReplyMessageId;
    @Enumerated(EnumType.STRING) @Column(name="slot1_missing_reason",length=16,updatable=false) private TeamTypes.MissingReason slot1MissingReason;
    @Column(name="slot2_child_work_item_id",length=64,updatable=false) private String slot2ChildWorkItemId;
    @Column(name="slot2_consultation_call_id",length=64,updatable=false) private String slot2ConsultationCallId;
    @Column(name="slot2_expert_call_id",length=64,updatable=false) private String slot2ExpertCallId;
    @Column(name="slot2_reply_message_id",updatable=false) private Long slot2ReplyMessageId;
    @Enumerated(EnumType.STRING) @Column(name="slot2_missing_reason",length=16,updatable=false) private TeamTypes.MissingReason slot2MissingReason;
    @Id @Column(length=64,updatable=false) private String id;
    @Column(name="session_id",nullable=false,length=64,updatable=false) private String sessionId;
    @Column(name="topic_id",nullable=false,length=64,updatable=false) private String topicId;
    @Column(name="work_item_id",nullable=false,length=64,updatable=false) private String workItemId;
    @Column(name="source_message_id",nullable=false,updatable=false) private Long sourceMessageId;
    @Column(name="message_cutoff_seq",nullable=false,updatable=false) private Long messageCutoffSeq;
    @Column(name="speaker_participant_id",nullable=false,length=64,updatable=false) private String speakerParticipantId;
    @Column(name="speaker_agent_identity_id",nullable=false,length=64,updatable=false) private String speakerAgentIdentityId;
    @Column(name="template_ref",nullable=false,length=64,updatable=false) private String templateRef;
    @Column(name="template_version",nullable=false,length=64,updatable=false) private String templateVersion;
    @Column(name="config_schema_version",nullable=false,updatable=false) private Integer configSchemaVersion;
    @Lob @Column(name="config_json",nullable=false,columnDefinition="MEDIUMTEXT",updatable=false) private String configJson;
    @Column(name="input_schema_version",nullable=false,updatable=false) private Integer inputSchemaVersion;
    @Lob @Column(name="input_json",nullable=false,columnDefinition="MEDIUMTEXT",updatable=false) private String inputJson;
    @Column(name="input_digest",nullable=false,length=64,updatable=false) private String inputDigest;
    @Column(name="config_digest",nullable=false,length=64,updatable=false) private String configDigest;
    @Column(name="token_counter",length=64,updatable=false) private String tokenCounter;
    @Column(name="input_token_count",updatable=false) private Long inputTokenCount;
    @Column(name="max_input_tokens",updatable=false) private Long maxInputTokens;
    @Column(name="max_output_tokens",nullable=false,updatable=false) private Long maxOutputTokens;
    @Column(name="timeout_millis",nullable=false,updatable=false) private Long timeoutMillis;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="created_at",nullable=false,updatable=false) private LocalDateTime createdAt;
}
