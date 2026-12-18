import type { TFunction } from 'i18next';
import type { AiChatMessage, AiChatSession } from '../types';
import { backgroundMessage } from './chatBackground';
import { chatTitle, maskChatSecrets } from './chatDisplay';
import { chatMessageText } from './chatFacts';

export interface SessionExportInput {
  session: AiChatSession;
  sessions: AiChatSession[];
  messages: Map<string, AiChatMessage[]>;
  includeChildren: boolean;
  exportedAt: string;
}

function line(value: string | null | undefined): string {
  return maskChatSecrets((value || '').replace(/\r\n/g, '\n').trim());
}

function sessionHeading(session: AiChatSession, depth: number, t: TFunction): string {
  const prefix = '#'.repeat(Math.min(6, 2 + depth));
  return `${prefix} ${line(chatTitle(session, t('sessionExport.untitled'))) || t('sessionExport.untitled')}\n\n`
    + `- ${t('sessionExport.sessionId')}: \`${session.id}\`\n`
    + `- ${t('sessionExport.agent')}: ${line(session.agentName) || t('sessionExport.unspecified')}\n`
    + `- ${t('sessionExport.provider')}: ${line(session.provider) || 'default'}\n`
    + `- ${t('sessionExport.parentSession')}: ${session.parentSessionId ? `\`${session.parentSessionId}\`` : t('sessionExport.none')}\n`
    + `- ${t('sessionExport.created')}: ${session.createdAt || t('sessionExport.unknown')}\n`
    + `- ${t('sessionExport.updated')}: ${session.updatedAt || t('sessionExport.unknown')}\n`;
}

function messageBlock(message: AiChatMessage, t: TFunction): string {
  if (message.role === 'background') {
    const { label, content, isTask } = backgroundMessage(message, t);
    const heading = `### ${label} · ${message.createdAt || t('sessionExport.timeUnknown')}\n`;
    const body = line(content);
    if (isTask && !body) return heading;
    // Keep reports and objectives literal, including embedded Markdown fences.
    return `${heading}\n${(body || t('sessionExport.noText')).replace(/^/gm, '    ')}\n`;
  }
  const role = message.role === 'user' ? t('sessionExport.user') : message.role === 'assistant' ? 'Assistant' : line(message.role);
  const attachments = (message.attachments || []).length
    ? `\n\n${t('sessionExport.attachments')}:\n${(message.attachments || []).map(item => `- ${line(item.name)} (${item.mediaType || t('sessionExport.unknown')}, ${item.sizeBytes ?? 0} bytes, \`${item.id}\`)`).join('\n')}`
    : '';
  return `### ${role} · ${message.createdAt || t('sessionExport.timeUnknown')}\n\n${line(chatMessageText(message, t)) || t('sessionExport.noText')}${attachments}\n`;
}

function collectIds(root: AiChatSession, sessions: AiChatSession[], includeChildren: boolean): AiChatSession[] {
  if (!includeChildren) return [root];
  const byParent = new Map<string, AiChatSession[]>();
  for (const session of sessions) {
    if (!session.parentSessionId) continue;
    const list = byParent.get(session.parentSessionId) || [];
    list.push(session);
    byParent.set(session.parentSessionId, list);
  }
  const result: AiChatSession[] = [];
  const visited = new Set<string>();
  const queue: Array<{ session: AiChatSession; depth: number }> = [{ session: root, depth: 0 }];
  while (queue.length && result.length < 200) {
    const current = queue.shift()!;
    if (visited.has(current.session.id)) continue;
    visited.add(current.session.id);
    result.push(current.session);
    for (const child of byParent.get(current.session.id) || []) {
      if (!visited.has(child.id)) queue.push({ session: child, depth: current.depth + 1 });
    }
  }
  return result;
}

/** Pure builder so tests can cover child recursion and malformed cycles without network. */
export function buildSessionMarkdown(input: SessionExportInput, t: TFunction): string {
  const ordered = collectIds(input.session, input.sessions, input.includeChildren);
  const header = `# ${t('sessionExport.title')}\n\n`
    + `- ${t('sessionExport.exportedAt')}: ${input.exportedAt}\n`
    + `- ${t('sessionExport.rootSession')}: \`${input.session.id}\`\n`
    + `- ${t('sessionExport.includeChildren')}: ${input.includeChildren ? t('common.yes') : t('common.no')}\n`
    + `- ${t('sessionExport.contextNote')}\n\n`
    + `> ${t('sessionExport.irreversibleNote')}\n\n`;
  const body = ordered.map((session, index) => {
    const messages = input.messages.get(session.id) || [];
    return `${sessionHeading(session, index === 0 ? 0 : 1, t)}`
      + (messages.length ? `\n${messages.map(message => messageBlock(message, t)).join('\n')}` : `\n${t('sessionExport.noMessages')}\n`);
  }).join('\n---\n\n');
  return header + body;
}

export function safeExportFilename(session: AiChatSession, exportedAt: string): string {
  const stamp = exportedAt.replace(/[-:]/g, '').replace(/\..*/, '').replace('T', '-');
  const title = chatTitle(session, session.id).replace(/[\\/:*?"<>|\s]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 60);
  return `${title || 'easyshell-session'}-${stamp}.md`;
}

export function downloadMarkdown(filename: string, content: string): void {
  const blob = new Blob([content], { type: 'text/markdown;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename;
  anchor.rel = 'noopener';
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  URL.revokeObjectURL(url);
}

export async function exportSessionMarkdown(sessionId: string, includeChildren: boolean, t: TFunction): Promise<void> {
  // Load the API layer only when the user actually exports; keeps sidebar module init light.
  const { getChatMessages, getChatSessions } = await import('../api/ai');
  const sessionsResponse = await getChatSessions();
  if (sessionsResponse.code !== 200 || !sessionsResponse.data) throw new Error('sessions unavailable');
  const sessions = sessionsResponse.data;
  const root = sessions.find(session => session.id === sessionId);
  if (!root) throw new Error('session unavailable');
  const ordered = collectIds(root, sessions, includeChildren);
  const messages = new Map<string, AiChatMessage[]>();
  for (const session of ordered) {
    const response = await getChatMessages(session.id);
    if (response.code !== 200) throw new Error('messages unavailable');
    messages.set(session.id, response.data || []);
  }
  const exportedAt = new Date().toISOString();
  downloadMarkdown(safeExportFilename(root, exportedAt),
    buildSessionMarkdown({ session: root, sessions, messages, includeChildren, exportedAt }, t));
}
