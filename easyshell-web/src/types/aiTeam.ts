/** Wire types mirrored from TeamRequests, TeamViews and TeamTypes. No client execution scope. */
export type TeamSessionMode = 'DIRECT' | 'GROUP';
/** Only a server-reported mode is authoritative; absence does not imply STRICT. */
export type TeamBudgetMode = 'STRICT' | 'ACTUAL_USAGE';
export type TeamParticipantState = 'ACTIVE' | 'LEFT' | 'UNAVAILABLE';
export type TeamTopicState = 'OPEN' | 'PAUSED' | 'CLOSED';
export type TeamProducer = 'ORCHESTRATOR' | 'PLATFORM_ADAPTER' | 'SESSION_SERVICE';
export type TeamExecutionState = 'QUEUED' | 'RUNNING' | 'WAITING_USER' | 'PAUSED' | 'CANCELLING' | 'FINISHED';
export type TeamExecutionOutcome = 'COMPLETED' | 'PARTIAL' | 'FAILED' | 'CANCELLED' | 'UNKNOWN';
export type TeamCallKind = 'MODEL' | 'TOOL' | 'CONSULTATION';
export type TeamCallStatus = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED' | 'UNKNOWN';
/** APPLIED means local application, never model or platform completion. */
export type TeamReceptionStatus = 'ACCEPTED' | 'APPLIED' | 'REJECTED';
export type TeamOperationType = 'SEND_MESSAGE' | 'CREATE_SESSION' | 'INVITE_PARTICIPANT'
  | 'LEAVE_PARTICIPANT' | 'CREATE_TOPIC' | 'ARCHIVE_SESSION' | 'PAUSE_TOPIC' | 'RESUME_TOPIC';

export interface TeamQualification {
  budgetMode?: TeamBudgetMode;
  historyReadable: boolean;
  messageStoreAvailable: boolean;
  conversationAvailable: boolean;
  executionAvailable: boolean;
  reason: string;
}
export interface TeamSession {
  budgetMode?: TeamBudgetMode;
  id: string;
  title: string | null;
  mode: TeamSessionMode;
  resourceAgentId: string | null;
  coordinatorParticipantId: string | null;
  revision: string;
  archivedAt: string | null;
  qualification: TeamQualification;
}
export interface TeamParticipant {
  id: string;
  sessionId: string;
  kind: 'USER' | 'AGENT';
  userId: string | null;
  agentIdentityId: string | null;
  role: 'USER' | 'COORDINATOR' | 'EXPERT' | 'RESOURCE_REPRESENTATIVE';
  state: TeamParticipantState;
  displayNameSnapshot: string | null;
  joinedAt: string;
  leftAt: string | null;
  revision: string;
}
export interface TeamTopic {
  id: string;
  sessionId: string;
  title: string;
  coordinatorParticipantId: string | null;
  state: TeamTopicState;
  revision: string;
}
export interface TeamActor {
  kind: 'USER' | 'AGENT' | 'SYSTEM';
  userId: string | null;
  participantId: string | null;
  agentIdentityId: string | null;
  producer: TeamProducer | null;
  displayNameSnapshot: string | null;
}
export interface TeamProvenance {
  type: 'USER_SUBMISSION' | 'SYSTEM_EVENT' | 'LEGACY_UNATTRIBUTED' | 'AGENT_RUN';
  receptionOperationId: string | null;
  eventId: string | null;
  producer: TeamProducer | null;
  legacyMessageId: string | null;
  workItemId: string | null;
  runId: string | null;
  callId: string | null;
}
export interface TeamMention { participantId: string; purpose: 'ADDRESS' }
export interface TeamMessage {
  id: string;
  sessionId: string;
  messageSeq: string | null;
  topicId: string | null;
  sender: TeamActor | null;
  kind: 'TEXT' | 'PROGRESS' | 'PLAN_PROPOSAL' | 'DECISION_REFERENCE' | 'RESULT';
  content: string;
  mentions: TeamMention[];
  replyToMessageId: string | null;
  createdAt: string;
  provenance: TeamProvenance;
}
export interface TeamError { reason: string; retryable: boolean }
export interface TeamResult {
  sessionId: string;
  messageId: string | null;
  topicId: string | null;
  participantId: string | null;
  workItemIds: string[];
}
export interface TeamReception {
  receptionOperationId: string;
  sessionId: string;
  requesterUserId: string;
  operationType: TeamOperationType;
  status: TeamReceptionStatus;
  createdAt: string;
  updatedAt: string;
  idempotencyExpiresAt: string;
  result: TeamResult | null;
  error: TeamError | null;
}
export interface TeamPage<T> {
  items: T[];
  nextCursor: string | null;
  hasMore: boolean;
  /** History returns an event watermark here; it is not the older-message cursor. */
  snapshotCursor: string | null;
}
export interface TeamWorkItemChanged {
  workItemId: string;
  topicId: string;
  activeRunId: string | null;
  revision: string;
  state: TeamExecutionState;
  outcome: TeamExecutionOutcome | null;
  initiatorUserId: string;
  executionOwnerId: string | null;
}
export interface TeamRunChanged {
  workItemId: string;
  runId: string;
  topicId: string;
  attempt: number;
  revision: string;
  state: TeamExecutionState;
  outcome: TeamExecutionOutcome | null;
}
export interface TeamCallChanged {
  workItemId: string;
  runId: string;
  callId: string;
  topicId: string;
  revision: string;
  callKind: TeamCallKind;
  status: TeamCallStatus;
  speakerParticipantId: string | null;
  speakerAgentIdentityId: string | null;
  usageStatus: 'UNKNOWN' | 'REPORTED' | 'NOT_SENT';
  settlementState: 'RESERVED' | 'SETTLED';
  settledModelCalls: string;
  settledTokens: string;
  reservedTokens: string;
}
interface TeamEventEnvelope {
  schemaVersion: number;
  eventId: string;
  sessionId: string;
  seq: string;
  occurredAt: string;
  topicId: string | null;
  actor: TeamActor | null;
}
export type TeamEvent = TeamEventEnvelope & (
  | { type: 'message.created'; payload: { messageId: string; messageSeq: string } }
  | { type: 'reception.changed'; payload: { receptionOperationId: string; status: TeamReceptionStatus; result: TeamResult | null; error: TeamError | null } }
  | { type: 'participant.changed'; payload: { participantId: string; revision: string; state: TeamParticipantState } }
  | { type: 'topic.changed'; payload: { topicId: string; revision: string; state: TeamTopicState } }
  | { type: 'work_item.changed'; payload: TeamWorkItemChanged }
  | { type: 'run.changed'; payload: TeamRunChanged }
  | { type: 'call.changed'; payload: TeamCallChanged }
);

export interface CreateTeamSessionRequest {
  title: string | null;
  mode?: TeamSessionMode;
  resourceAgentId?: string | null;
}
export interface TeamRevisionRequest { expectedRevision: string }
export interface InviteTeamParticipantRequest extends TeamRevisionRequest { registeredIdentityRef: string }
export interface CreateTeamTopicRequest extends TeamRevisionRequest { title: string }
export interface SendTeamMessageRequest {
  topicId: string;
  content: string;
  mentions?: TeamMention[];
  replyToMessageId?: string | null;
  expectedTopicRevision: string;
}
export interface TeamHistoryQuery { topicId?: string; cursor?: string; limit?: number }
export interface TeamEventsQuery { topicId?: string; cursor?: string; limit?: number }
export interface LookupTeamReceptionRequest {
  operationType: Exclude<TeamOperationType, 'CREATE_SESSION'>;
  idempotencyKey: string;
}

/** TeamExecutionViews has no history snapshot watermark or internal execution JSON. */
export interface TeamExecutionPage<T> {
  items: T[];
  nextCursor: string | null;
  hasMore: boolean;
}
export interface TeamWork {
  budgetMode?: TeamBudgetMode;
  id: string;
  sessionId: string;
  topicId: string;
  state: TeamExecutionState;
  /** UNKNOWN remains unresolved; callers must query rather than automatically retry. */
  outcome: TeamExecutionOutcome | null;
  revision: string;
  activeRunId: string | null;
  callsAdmitted: string;
  reservedTokens: string;
  consumedTokens: string;
  createdAt: string;
  deadlineAt: string;
  /** Only the root can be cancelled; older servers may omit this field. */
  root?: boolean;
  /** Absent on older servers; unknown usage is not an over-reservation report. */
  usageOverReservation?: boolean;
}
export interface TeamRun {
  id: string;
  workItemId: string;
  attempt: string;
  state: TeamExecutionState;
  outcome: TeamExecutionOutcome | null;
  revision: string;
  startedAt: string | null;
  finishedAt: string | null;
}
export interface TeamCall {
  id: string;
  runId: string;
  workItemId: string;
  kind: TeamCallKind;
  status: TeamCallStatus;
  revision: string;
  usageStatus: 'UNKNOWN' | 'REPORTED' | 'NOT_SENT';
  settlementState: 'RESERVED' | 'SETTLED';
  reservedTokens: string;
  settledTokens: string;
  usageRevision: string;
  startedAt: string | null;
  finishedAt: string | null;
}
export interface TeamWorkQuery { topicId?: string; cursor?: string; limit?: number }
