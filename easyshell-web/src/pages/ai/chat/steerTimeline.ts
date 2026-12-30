import type { AiChatMessage, AgentEvent } from '../../../types';
import { parseChatTimestamp } from './timeline';

export interface SteerTimelineResult {
  messages: AiChatMessage[];
  inserted: boolean;
}

function insertServerMessage(
  messages: AiChatMessage[],
  incoming: AiChatMessage,
  fallbackCreatedAt: string,
): { messages: AiChatMessage[]; changed: boolean } {
  const existingIdx = messages.findIndex(message => message.id === incoming.id);
  if (existingIdx >= 0) {
    const existing = messages[existingIdx];
    const addSegments = !existing.segments?.length && incoming.segments?.length;
    const addModel = incoming.actualModel && existing.actualModel === undefined && existing.role === 'assistant'
      && existing.sessionId === incoming.sessionId
      && (existing.sourceSessionId ?? existing.sessionId) === incoming.sessionId;
    if (addSegments || addModel) {
      const updated = [...messages];
      updated[existingIdx] = {
        ...existing,
        ...(addSegments ? { segments: incoming.segments } : {}),
        ...(addModel ? { actualModel: incoming.actualModel } : {}),
      };
      return { messages: updated, changed: true };
    }
    return { messages, changed: false };
  }
  const laterIndex = messages.findIndex(message => Number.isFinite(message.id) && message.id > incoming.id);
  const insertionIndex = laterIndex >= 0 ? laterIndex : messages.length;
  let insertedAt = incoming.createdAt;
  if (!insertedAt) {
    const fallback = parseChatTimestamp(fallbackCreatedAt);
    if (insertionIndex < messages.length) {
      const target = parseChatTimestamp(messages[insertionIndex].createdAt);
      if (Number.isFinite(target)) {
        const before = target - 1;
        insertedAt = new Date(before > 0 ? before : target).toISOString();
      } else if (Number.isFinite(fallback)) {
        insertedAt = new Date(fallback).toISOString();
      } else {
        insertedAt = fallbackCreatedAt;
      }
    } else {
      let latest = Number.isFinite(fallback) ? fallback : Date.now();
      for (const item of messages) {
        const parsed = parseChatTimestamp(item.createdAt);
        if (Number.isFinite(parsed) && parsed >= latest) {
          latest = parsed + 1;
        }
      }
      insertedAt = new Date(latest).toISOString();
    }
  }
  const row: AiChatMessage = { ...incoming, createdAt: insertedAt };
  return {
    messages: [
      ...messages.slice(0, insertionIndex),
      row,
      ...messages.slice(insertionIndex),
    ],
    changed: true,
  };
}

/**
 * STEER_ADMITTED is emitted at a model round boundary right after Phase A seals the pre-steer
 * assistant segment (if any) and persists the admitted inputs, BEFORE the post-steer
 * model turn streams its first token. Live, replay, and compact reset all deduplicate by server id.
 */
export function applySteerAdmitted(
  messages: AiChatMessage[],
  event: AgentEvent,
  sessionId: string,
  fallbackCreatedAt = new Date().toISOString(),
  actualModel?: string,
): SteerTimelineResult {
  if (event.type !== 'STEER_ADMITTED') {
    return { messages, inserted: false };
  }
  let next = messages;
  let changed = false;
  if (event.messageId != null && Number.isFinite(event.messageId)) {
    const sealed = insertServerMessage(
      next,
      {
        id: event.messageId,
        sessionId,
        role: 'assistant',
        content: event.content ?? '',
        ...(actualModel ? { actualModel } : {}),
        ...(event.segments?.length ? { segments: event.segments } : {}),
        createdAt: event.sealedCreatedAt || '',
      },
      fallbackCreatedAt,
    );
    next = sealed.messages;
    changed = changed || sealed.changed;
  }
  for (const steer of event.admittedSteers ?? []) {
    if (steer == null || steer.messageId == null || !Number.isFinite(steer.messageId) || !steer.content) continue;
    const inserted = insertServerMessage(
      next,
      {
        id: steer.messageId,
        sessionId,
        role: steer.role ?? 'user',
        content: steer.content,
        createdAt: steer.createdAt || '',
      },
      fallbackCreatedAt,
    );
    next = inserted.messages;
    changed = changed || inserted.changed;
  }
  return { messages: next, inserted: changed };
}

/**
 * STEER_APPLIED is emitted once after the model confirms the turn. Recovery snapshots,
 * event replay and history reloads can all carry the same persisted message again, so
 * insertion is keyed by the server message id.
 *
 * Server ids are monotonic. When a later row is already present (the final assistant
 * reply of a recovered turn), the steer belongs before it, not after it.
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
  const result = insertServerMessage(
    messages,
    {
      id: event.messageId,
      sessionId,
      role: event.messageRole ?? 'user',
      content: event.content,
      createdAt: '',
    },
    createdAt,
  );
  return { messages: result.messages, inserted: result.changed };
}
