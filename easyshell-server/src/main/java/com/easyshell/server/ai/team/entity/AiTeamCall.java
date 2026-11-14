package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import com.easyshell.server.ai.team.entity.TeamTypes.*;

@Getter @Setter @NoArgsConstructor @Entity @Table(name="ai_team_call")
public class AiTeamCall {
    @Enumerated(EnumType.STRING) @Column(name="budget_mode",nullable=false,length=16,updatable=false) private com.easyshell.server.ai.team.model.TeamBudgetMode budgetMode = com.easyshell.server.ai.team.model.TeamBudgetMode.STRICT;
    @Enumerated(EnumType.STRING) @Column(name="model_phase",length=16,updatable=false) private ModelPhase modelPhase = ModelPhase.SINGLE;
    @Column(name="requester_work_item_id",length=64,updatable=false) private String requesterWorkItemId;
    @Column(name="recipient_participant_id",length=64,updatable=false) private String recipientParticipantId;
    @Column(name="root_admission_fence",updatable=false) private Long rootAdmissionFence;
    @Column(name="root_cancellation_generation",updatable=false) private Long rootCancellationGeneration;
    @Column(name="decision_schema_version") private Integer decisionSchemaVersion;
    @Lob @Column(name="decision_json",columnDefinition="MEDIUMTEXT") private String decisionJson;
    @Column(name="decision_digest",length=64) private String decisionDigest;
    @Column(name="model_work_item_id",length=64,insertable=false,updatable=false) private String modelWorkItemId;
    @Column(name="model_phase_key",length=16,insertable=false,updatable=false) private String modelPhaseKey;
    @Column(name="consultation_work_item_id",length=64,insertable=false,updatable=false) private String consultationWorkItemId;
    @Id @Column(length=64,updatable=false) private String id;
    @Column(name="session_id",nullable=false,length=64,updatable=false) private String sessionId;
    @Column(name="topic_id",nullable=false,length=64,updatable=false) private String topicId;
    @Column(name="work_item_id",nullable=false,length=64,updatable=false) private String workItemId;
    @Column(name="run_id",nullable=false,length=64,updatable=false) private String runId;
    @Column(name="parent_call_id",length=64,updatable=false) private String parentCallId;
    @Column(name="retry_of_call_id",length=64,updatable=false) private String retryOfCallId;
    @Enumerated(EnumType.STRING) @Column(name="call_kind",nullable=false,length=16,updatable=false) private CallKind callKind;
    @Enumerated(EnumType.STRING) @Column(nullable=false,length=16) private CallStatus status;
    @Column(nullable=false) private Long revision = 0L;
    @Column(name="scope_snapshot_id",nullable=false,length=64,updatable=false) private String scopeSnapshotId;
    @Column(name="model_input_id",length=64,updatable=false) private String modelInputId;
    @Column(name="admission_fence",nullable=false,updatable=false) private Long admissionFence;
    @Column(name="speaker_participant_id",nullable=false,length=64,updatable=false) private String speakerParticipantId;
    @Column(name="speaker_agent_identity_id",nullable=false,length=64,updatable=false) private String speakerAgentIdentityId;
    @Column(name="requester_participant_id",nullable=false,length=64,updatable=false) private String requesterParticipantId;
    @Column(name="request_digest",nullable=false,length=64,updatable=false) private String requestDigest;
    @Column(name="provider_tool_call_id",length=128) private String providerToolCallId;
    @Column(name="reservation_id",nullable=false,length=64,updatable=false) private String reservationId;
    @Column(name="reserved_model_calls",nullable=false,updatable=false) private Long reservedModelCalls;
    @Column(name="reserved_tool_calls",nullable=false,updatable=false) private Long reservedToolCalls = 0L;
    @Column(name="reserved_tokens",nullable=false,updatable=false) private Long reservedTokens;
    @Enumerated(EnumType.STRING) @Column(name="settlement_state",nullable=false,length=16) private SettlementState settlementState;
    @Column(name="settled_model_calls",nullable=false) private Long settledModelCalls = 0L;
    @Column(name="settled_tool_calls",nullable=false) private Long settledToolCalls = 0L;
    @Column(name="settled_tokens",nullable=false) private Long settledTokens = 0L;
    @Column(name="settlement_revision",nullable=false) private Long settlementRevision = 0L;
    @Column(name="usage_revision",nullable=false) private Long usageRevision = 0L;
    @Enumerated(EnumType.STRING) @Column(name="usage_status",nullable=false,length=16) private UsageStatus usageStatus = UsageStatus.UNKNOWN;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="created_at",nullable=false,updatable=false) private LocalDateTime createdAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="started_at") private LocalDateTime startedAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="finished_at") private LocalDateTime finishedAt;
    @Column(name="error_reason",length=64) private String errorReason;
    @Lob @Column(name="result_ref_json",columnDefinition="MEDIUMTEXT") private String resultRefJson;
    @Lob @Column(name="usage_json",columnDefinition="MEDIUMTEXT") private String usageJson;
}
