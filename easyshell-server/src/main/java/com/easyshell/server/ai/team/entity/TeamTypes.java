package com.easyshell.server.ai.team.entity;

/** Persisted team vocabulary; deployment admission may support only a subset. */
public final class TeamTypes {
    private TeamTypes() {}
    public enum SessionMode { DIRECT, GROUP }
    public enum IdentityKind { PROFESSIONAL, RESOURCE }
    public enum IdentityState { ACTIVE, UNAVAILABLE }
    public enum ParticipantKind { USER, AGENT }
    public enum ParticipantRole { USER, COORDINATOR, EXPERT, RESOURCE_REPRESENTATIVE }
    public enum ParticipantState { ACTIVE, LEFT, UNAVAILABLE }
    public enum TopicState { OPEN, PAUSED, CLOSED }
    public enum ActorKind { USER, AGENT, SYSTEM }
    public enum Producer { ORCHESTRATOR, PLATFORM_ADAPTER, SESSION_SERVICE }
    public enum ProvenanceType { USER_SUBMISSION, SYSTEM_EVENT, LEGACY_UNATTRIBUTED, AGENT_RUN }
    public enum ExecutionState { QUEUED, RUNNING, WAITING_USER, WAITING_CHILDREN, PAUSED, CANCELLING, FINISHED }
    public enum RuntimeMode { ROOT_ONLY, CONSULTATION_V1 }
    public enum ExecutionPlan { SINGLE_MODEL, ONE_ROUND_TWO_EXPERTS }
    public enum CollaborationStage { NONE, PLANNING, CONSULTING, SUMMARIZING, FINISHED }
    public enum ModelPhase { SINGLE, PLANNING, EXPERT, SUMMARY }
    public enum MissingReason { FAILED, CANCELLED, REMOTE_UNKNOWN }
    public enum ExecutionOutcome { COMPLETED, PARTIAL, FAILED, CANCELLED, UNKNOWN }
    public enum CallKind { MODEL, TOOL, CONSULTATION }
    public enum CallStatus { QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED, UNKNOWN }
    public enum SettlementState { RESERVED, SETTLED }
    public enum UsageStatus { UNKNOWN, REPORTED, NOT_SENT }
    public enum MessageKind { TEXT, PROGRESS, PLAN_PROPOSAL, DECISION_REFERENCE, RESULT, CONSULTATION_REQUEST, CONSULTATION_REPLY }
    public enum MentionPurpose { ADDRESS, CONSULT }
    public enum ReceptionStatus { ACCEPTED, APPLIED, REJECTED }
    public enum OperationType {
        SEND_MESSAGE, CREATE_SESSION, INVITE_PARTICIPANT, LEAVE_PARTICIPANT,
        CREATE_TOPIC, ARCHIVE_SESSION, PAUSE_TOPIC, RESUME_TOPIC
    }
}
