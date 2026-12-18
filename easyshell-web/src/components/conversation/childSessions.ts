import type { WorkspaceStatusSnapshot } from '../../api/workspaceStatus';
import type { AiChatSession } from '../../types';

/** The status feed discovers membership, but only the session list supplies display metadata. */
export function knownChildren(parentId: string, sessions: AiChatSession[], status?: WorkspaceStatusSnapshot) {
  if (!status?.sessions.some(item => item.sessionId === parentId)) return undefined;
  const children = sessions.filter(item => item.parentSessionId === parentId && !item.archivedAt);
  const ids = new Set(children.map(item => item.id));
  const advertised = status.sessions.filter(item => item.parentSessionId === parentId);
  return advertised.length === ids.size && advertised.every(item => ids.has(item.sessionId)) ? children : undefined;
}
