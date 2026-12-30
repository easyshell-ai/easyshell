import type { AiChatRequest } from '../types';
import { submissionAttachmentIds, type PendingChatAttachment } from '../api/chatAttachments';
import { hasResourceDirective, splitDraftResources } from '../utils/chatResources';
import { viewerZone } from '../utils/timeZone';
import type { TargetSelection } from './chatTargetPreferences';

export interface ChatAdmission {
  sessionId: string | null;
  status: 'loading' | 'legacy' | 'bound' | 'blocked';
  reason?: 'temporary' | 'denied' | 'missing' | 'invalid';
  conversationAvailable: boolean;
}

export function canSubmit(sessionId: string | null, resource?: ChatAdmission) {
  return !resource || (resource.sessionId === sessionId
    && (resource.status === 'legacy' || (resource.status === 'bound' && resource.conversationAvailable)));
}

export function validReferences(request: AiChatRequest) {
  if (!hasResourceDirective(request.message)) return true;
  const draft = splitDraftResources(request.message);
  return !draft.referenceConflict && (!draft.hasReference || (!!draft.body.trim() && request.enableTools && !request.attachmentIds?.length));
}

export function turnTargets(message: string, kind: 'direct' | 'followUp', selection: TargetSelection | undefined, emptyWorkspace: boolean) {
  // Steer inherits omitted settings from the active execution. Pin a default
  // follow-up to no hosts unless a resource directive supplies its own scope.
  // Server-owned scopes must omit even an explicit empty list.
  if (!selection) return undefined;
  if (selection.ids) return selection.ids;
  if (emptyWorkspace || (kind === 'followUp' && !splitDraftResources(message).selected.size)) return [];
}

export function sameIds(actual: string[] | undefined, expected: string[] | undefined) {
  return actual === expected || (!!actual && !!expected && actual.length === expected.length
    && actual.every((id, i) => id === expected[i]));
}

type ComposerSettings = Pick<AiChatRequest, 'provider' | 'model' | 'reasoningEffort' | 'executionMode' | 'enableTools' | 'agentKey'>;

/** Only new turns use the composer. A delivery retry already has a frozen wire request. */
export function composeTurn(message: string, settings: ComposerSettings,
  scope: { sessionId: string | null; workspaceId: number | null; targets?: string[] },
  files: PendingChatAttachment[]): AiChatRequest {
  const { sessionId, workspaceId, targets } = scope;
  const { provider, model, reasoningEffort, executionMode, enableTools, agentKey } = settings;
  const attachmentIds = submissionAttachmentIds(files);
  return {
    message, sessionId: sessionId || undefined, executionMode, viewerZone: viewerZone(),
    provider, model: model || undefined, enableTools: executionMode === 'PLAN' || enableTools,
    ...(reasoningEffort ? { reasoningEffort } : {}),
    ...(agentKey ? { agentKey } : {}),
    ...(!sessionId ? { workspaceClusterId: workspaceId } : {}),
    ...(targets ? { targetAgentIds: [...targets] } : {}),
    ...(attachmentIds.length ? { attachmentIds } : {}),
  };
}
