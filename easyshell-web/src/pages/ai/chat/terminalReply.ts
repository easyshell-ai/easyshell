import type { AiChatMessage } from '../../../types';
import type { ChatContextView } from '../../../api/chatContext';
import type { ChatRunSnapshot, TerminalChatReply } from './types';

export function findTerminalAssistant(messages: readonly AiChatMessage[], sessionId: string, id?: number | null) {
  return id == null ? undefined : messages.find(message =>
    message.id === id && message.role === 'assistant' && message.sessionId === sessionId);
}

export function exactRunAssistantId(reply: TerminalChatReply, run?: ChatRunSnapshot) {
  if (!reply.runId || run?.runId !== reply.runId || run.sessionId !== reply.sessionId) return undefined;
  return run.assistantMessageId;
}

export function contextContainsTerminalAssistant(view: ChatContextView, assistantId?: number | null) {
  // An absent row is not evidence of exclusion. Only this exact assistant in
  // active history or in the explicit reverted suffix settles the local reply.
  return !!(findTerminalAssistant(view.activeMessages, view.sessionId, assistantId)
    || findTerminalAssistant(view.revertedMessages ?? [], view.sessionId, assistantId));
}
