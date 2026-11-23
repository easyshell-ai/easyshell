import type { AiChatMessage, AgentEvent } from '../../../types';
import { parseChatTimestamp } from './timeline';

export interface SteerTimelineResult {
  messages: AiChatMessage[];
  inserted: boolean;
}

/**
 * STEER_APPLIED is emitted once after the model confirms the turn. Recovery snapshots,
 * event replay and history reloads can all carry the same persisted message again, so
 * insertion is keyed by the server message id.
 *
 * Server ids are monotonic. When a later row is already present (the final assistant
 * reply of a recovered turn), the steer user turn belongs before it, not after it.
 */
export function appendSteerApplied(
  messages: AiChatMessage[],
  event: AgentEvent,
  sessionId: string,
  createdAt = new Date().toISOString(),
): SteerTimelineResult {
  if (event.type !== 'STEER_APPLIED' || event.messageId == null || !event.content) {
    return { messages, inserted: false };
  }
  if (messages.some(message => message.id === event.messageId)) {
    return { messages, inserted: false };
  }
  const laterIndex = messages.findIndex(message => Number.isFinite(message.id) && message.id > event.messageId!);
  const insertionIndex = laterIndex >= 0 ? laterIndex : messages.length;
  // Keep the synthetic timestamp ordered against the row it was inserted before,
  // so a createdAt sort cannot move the steer behind that later message.
  let insertedAt = createdAt;
  if (insertionIndex < messages.length) {
    const target = parseChatTimestamp(messages[insertionIndex].createdAt);
    const fallback = parseChatTimestamp(createdAt);
    if (Number.isFinite(target)) {
      const before = target - 1;
      insertedAt = new Date(before > 0 ? before : target).toISOString();
    } else if (Number.isFinite(fallback)) {
      insertedAt = new Date(fallback).toISOString();
    }
  }
  const steerMessage: AiChatMessage = {
    id: event.messageId,
    sessionId,
    role: 'user',
    content: event.content,
    createdAt: insertedAt,
  };
  return {
    messages: [
      ...messages.slice(0, insertionIndex),
      steerMessage,
      ...messages.slice(insertionIndex),
    ],
    inserted: true,
  };
}
