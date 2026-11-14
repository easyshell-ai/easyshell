import request from './request';
import type { ApiResponse } from '../types';
import type {
  CreateTeamSessionRequest, CreateTeamTopicRequest, InviteTeamParticipantRequest,
  LookupTeamReceptionRequest, SendTeamMessageRequest, TeamEvent, TeamEventsQuery,
  TeamHistoryQuery, TeamMessage, TeamPage, TeamParticipant, TeamReception,
  TeamRevisionRequest, TeamSession, TeamTopic,
  TeamCall, TeamExecutionPage, TeamRun, TeamWork, TeamWorkQuery,
} from '../types/aiTeam';

/** Controller-owner alignment contract, not a claim that deployment has enabled these routes. */
const root = '/v1/ai/team';
const sessionPath = (id: string) => `${root}/sessions/${encodeURIComponent(id)}`;
const writeHeaders = (key: string) => ({ headers: { 'Idempotency-Key': key } });

export function createTeamSession(data: CreateTeamSessionRequest, key: string): Promise<ApiResponse<TeamReception>> {
  return request.post(`${root}/sessions`, {
    title: data.title, mode: data.mode, resourceAgentId: data.resourceAgentId,
  }, writeHeaders(key));
}
export function getTeamSession(id: string): Promise<ApiResponse<TeamSession>> {
  return request.get(sessionPath(id));
}
export function getTeamParticipants(id: string): Promise<ApiResponse<TeamParticipant[]>> {
  return request.get(`${sessionPath(id)}/participants`);
}
export function getTeamTopics(id: string): Promise<ApiResponse<TeamTopic[]>> {
  return request.get(`${sessionPath(id)}/topics`);
}
export function getTeamMessages(id: string, query: TeamHistoryQuery = {}): Promise<ApiResponse<TeamPage<TeamMessage>>> {
  return request.get(`${sessionPath(id)}/messages`, {
    params: { topicId: query.topicId, cursor: query.cursor, limit: query.limit },
  });
}
/** Read-only persisted-event replay; this is not the legacy model-starting POST stream. */
export function getTeamEvents(id: string, query: TeamEventsQuery = {}): Promise<ApiResponse<TeamPage<TeamEvent>>> {
  return request.get(`${sessionPath(id)}/events`, {
    params: { topicId: query.topicId, cursor: query.cursor, limit: query.limit },
  });
}
export function sendTeamMessage(id: string, data: SendTeamMessageRequest, key: string): Promise<ApiResponse<TeamReception>> {
  return request.post(`${sessionPath(id)}/messages`, {
    topicId: data.topicId, content: data.content,
    mentions: data.mentions?.map(mention => ({ participantId: mention.participantId, purpose: mention.purpose })) ?? [],
    replyToMessageId: data.replyToMessageId, expectedTopicRevision: data.expectedTopicRevision,
  }, writeHeaders(key));
}
export function inviteTeamParticipant(id: string, data: InviteTeamParticipantRequest, key: string): Promise<ApiResponse<TeamReception>> {
  return request.post(`${sessionPath(id)}/participants`, {
    registeredIdentityRef: data.registeredIdentityRef, expectedRevision: data.expectedRevision,
  }, writeHeaders(key));
}
export function leaveTeamParticipant(id: string, participantId: string, data: TeamRevisionRequest, key: string): Promise<ApiResponse<TeamReception>> {
  return request.post(`${sessionPath(id)}/participants/${encodeURIComponent(participantId)}/leave`, {
    expectedRevision: data.expectedRevision,
  }, writeHeaders(key));
}
export function createTeamTopic(id: string, data: CreateTeamTopicRequest, key: string): Promise<ApiResponse<TeamReception>> {
  return request.post(`${sessionPath(id)}/topics`, {
    title: data.title, expectedRevision: data.expectedRevision,
  }, writeHeaders(key));
}
export function getTeamReception(id: string, receptionId: string): Promise<ApiResponse<TeamReception>> {
  return request.get(`${sessionPath(id)}/reception-operations/${encodeURIComponent(receptionId)}`);
}
/** Lookup keys stay in the POST body, never URL/query or a new write idempotency header. */
export function lookupTeamReception(id: string, data: LookupTeamReceptionRequest): Promise<ApiResponse<TeamReception>> {
  return request.post(`${sessionPath(id)}/reception-operations/by-idempotency-key`, {
    operationType: data.operationType, idempotencyKey: data.idempotencyKey,
  });
}
export function lookupTeamSessionCreation(idempotencyKey: string): Promise<ApiResponse<TeamReception>> {
  return request.post(`${root}/reception-operations/by-idempotency-key`, { idempotencyKey });
}

const workPath = (sessionId: string, workItemId: string) =>
  `${sessionPath(sessionId)}/work-items/${encodeURIComponent(workItemId)}`;
const runPath = (sessionId: string, workItemId: string, runId: string) =>
  `${workPath(sessionId, workItemId)}/runs/${encodeURIComponent(runId)}`;

export function getTeamWorkItems(id: string, query: TeamWorkQuery = {}): Promise<ApiResponse<TeamExecutionPage<TeamWork>>> {
  return request.get(`${sessionPath(id)}/work-items`, {
    params: { topicId: query.topicId, cursor: query.cursor, limit: query.limit },
  });
}
export function getTeamWorkItem(id: string, workItemId: string): Promise<ApiResponse<TeamWork>> {
  return request.get(workPath(id, workItemId));
}
export function getTeamRun(id: string, workItemId: string, runId: string): Promise<ApiResponse<TeamRun>> {
  return request.get(runPath(id, workItemId, runId));
}
export function getTeamCall(id: string, workItemId: string, runId: string, callId: string): Promise<ApiResponse<TeamCall>> {
  return request.get(`${runPath(id, workItemId, runId)}/calls/${encodeURIComponent(callId)}`);
}
/** Cancellation returns authoritative Work, not a Reception or proof of platform cancellation. */
export function cancelTeamWorkItem(id: string, workItemId: string, data: TeamRevisionRequest): Promise<ApiResponse<TeamWork>> {
  return request.post(`${workPath(id, workItemId)}/cancel`, { expectedRevision: data.expectedRevision });
}
