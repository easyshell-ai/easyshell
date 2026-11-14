package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import com.easyshell.server.ai.team.entity.TeamTypes.*;

@Getter @Setter @NoArgsConstructor @Entity @Table(name="ai_team_work_item")
public class AiTeamWorkItem {
    @Enumerated(EnumType.STRING) @Column(name="budget_mode",nullable=false,length=16,updatable=false) private com.easyshell.server.ai.team.model.TeamBudgetMode budgetMode = com.easyshell.server.ai.team.model.TeamBudgetMode.STRICT;
    @Enumerated(EnumType.STRING) @Column(name="execution_plan",nullable=false,length=32,updatable=false) private ExecutionPlan executionPlan = ExecutionPlan.SINGLE_MODEL;
    @Enumerated(EnumType.STRING) @Column(name="collaboration_stage",nullable=false,length=16) private CollaborationStage collaborationStage = CollaborationStage.NONE;
    @Column(name="child_slot",updatable=false) private Integer childSlot;
    @Column(name="cancellation_generation",nullable=false) private Long cancellationGeneration = 0L;
    @Column(name="root_cancellation_generation",updatable=false) private Long rootCancellationGeneration;
    @Column(name="source_planning_call_id",length=64,updatable=false) private String sourcePlanningCallId;
    @Column(name="source_decision_digest",length=64,updatable=false) private String sourceDecisionDigest;
    @Column(name="parent_reservation_id",length=64,updatable=false) private String parentReservationId;
    @Column(name="parent_reserved_model_calls",updatable=false) private Long parentReservedModelCalls;
    @Column(name="parent_reserved_tokens",updatable=false) private Long parentReservedTokens;
    @Enumerated(EnumType.STRING) @Column(name="parent_settlement_state",length=16) private SettlementState parentSettlementState;
    @Column(name="parent_settlement_revision") private Long parentSettlementRevision;
    @Id @Column(length=64, updatable=false) private String id;
    @Column(name="session_id",nullable=false,length=64,updatable=false) private String sessionId;
    @Column(name="topic_id",nullable=false,length=64,updatable=false) private String topicId;
    @Column(name="parent_work_item_id",length=64,updatable=false) private String parentWorkItemId;
    @Column(name="root_work_item_id",nullable=false,length=64,updatable=false) private String rootWorkItemId;
    @Column(nullable=false,updatable=false) private Integer depth = 0;
    @Column(name="consultation_round",nullable=false,updatable=false) private Integer consultationRound = 0;
    @Column(name="recipient_participant_id",nullable=false,length=64,updatable=false) private String recipientParticipantId;
    @Column(name="coordinator_participant_id",nullable=false,length=64) private String coordinatorParticipantId;
    @Column(name="execution_owner_id",nullable=false,length=64) private String executionOwnerId;
    @Column(name="initiator_user_id",nullable=false,updatable=false) private Long initiatorUserId;
    @Enumerated(EnumType.STRING) @Column(nullable=false,length=16) private ExecutionState state;
    @Enumerated(EnumType.STRING) @Column(length=16) private ExecutionOutcome outcome;
    @Column(nullable=false) private Long revision = 0L;
    @Column(name="active_run_id",length=64) private String activeRunId;
    @Column(name="scope_snapshot_id",nullable=false,length=64,updatable=false) private String scopeSnapshotId;
    @Column(name="scope_schema_version",nullable=false,updatable=false) private Integer scopeSchemaVersion;
    @Column(name="scope_membership_revision",updatable=false) private Long scopeMembershipRevision;
    @Column(name="scope_digest",nullable=false,length=64,updatable=false) private String scopeDigest;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="scope_captured_at",nullable=false,updatable=false) private LocalDateTime scopeCapturedAt;
    @Lob @Column(name="scope_snapshot_json",nullable=false,columnDefinition="MEDIUMTEXT",updatable=false) private String scopeSnapshotJson;
    @Column(name="binding_resource_agent_id",length=64,updatable=false) private String bindingResourceAgentId;
    @Column(name="parent_scope_snapshot_id",length=64,updatable=false) private String parentScopeSnapshotId;
    @Column(name="budget_schema_version",nullable=false,updatable=false) private Integer budgetSchemaVersion = 1;
    @Lob @Column(name="budget_json",nullable=false,columnDefinition="MEDIUMTEXT",updatable=false) private String budgetJson;
    @Column(name="max_model_calls",nullable=false,updatable=false) private Long maxModelCalls;
    @Column(name="max_tool_calls",nullable=false,updatable=false) private Long maxToolCalls = 0L;
    @Column(name="max_tokens",nullable=false,updatable=false) private Long maxTokens;
    @Column(name="max_depth",nullable=false,updatable=false) private Integer maxDepth = 0;
    @Column(name="max_rounds",nullable=false,updatable=false) private Integer maxRounds = 0;
    @Column(name="max_children",nullable=false,updatable=false) private Long maxChildren = 0L;
    @Column(name="max_calls",nullable=false,updatable=false) private Long maxCalls;
    @Column(name="children_admitted_total",nullable=false) private Long childrenAdmittedTotal = 0L;
    @Column(name="calls_admitted_total",nullable=false) private Long callsAdmittedTotal = 0L;
    @Column(name="rounds_started_total",nullable=false) private Integer roundsStartedTotal = 0;
    @Column(name="reserved_model_calls",nullable=false) private Long reservedModelCalls = 0L;
    @Column(name="reserved_tool_calls",nullable=false) private Long reservedToolCalls = 0L;
    @Column(name="reserved_tokens",nullable=false) private Long reservedTokens = 0L;
    @Column(name="consumed_model_calls",nullable=false) private Long consumedModelCalls = 0L;
    @Column(name="consumed_tool_calls",nullable=false) private Long consumedToolCalls = 0L;
    @Column(name="consumed_tokens",nullable=false) private Long consumedTokens = 0L;
    @Column(name="budget_revision",nullable=false) private Long budgetRevision = 0L;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="deadline_at",nullable=false,updatable=false) private LocalDateTime deadlineAt;
    @Column(name="lease_owner_id",length=64) private String leaseOwnerId;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="lease_expires_at") private LocalDateTime leaseExpiresAt;
    @Column(name="fence_token",nullable=false) private Long fenceToken = 0L;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="created_at",nullable=false,updatable=false) private LocalDateTime createdAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="updated_at",nullable=false) private LocalDateTime updatedAt;
}
