import type { AiChatMessage, AgentEvent } from '../../../types';

export interface SteerTimelineResult {
  messages: AiChatMessage[];
  inserted: boolean;
}

/**
 * STEER_APPLIED is emitted once after the model confirms the turn. Recovery snapshots,
 * event replay and history reloads can all carry the same persisted message again, so
 * insertion is keyed by the server message id.
 */
export function appendSteerApplied(
  messages: AiChatMessage[],
  event: AgentEvent,
  sessionId: string,
): SteerTimelineResult {
  if (event.type !== 'STEER_APPLIED' || event.messageId == null || !event.content) {
    return { messages, inserted: false };
  }
  if (messages.some(message => message.id === event.messageId)) {
    return { messages, inserted: false };
  }
  return {
    messages: [...messages, {
      id: event.messageId,
      sessionId,
      role: 'user',
      content: event.content,
      createdAt: new Date().toISOString(),
    }],
    inserted: true,
  };
}
