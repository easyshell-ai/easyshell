import type { AiChatMessage, AiChatSession } from '../types';
import { maskChatSecrets } from './chatDisplay';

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

function sessionHeading(session: AiChatSession, depth: number): string {
  const prefix = '#'.repeat(Math.min(6, 2 + depth));
  return `${prefix} ${line(session.title) || '未命名会话'}\n\n`
    + `- 会话 ID: \`${session.id}\`\n`
    + `- Agent: ${line(session.agentName) || '未指定'}\n`
    + `- 供应商: ${line(session.provider) || 'default'}\n`
    + `- 父会话: ${session.parentSessionId ? `\`${session.parentSessionId}\`` : '无'}\n`
    + `- 创建: ${session.createdAt || '未知'}\n`
    + `- 更新: ${session.updatedAt || '未知'}\n`;
}

function messageBlock(message: AiChatMessage): string {
  const role = message.role === 'user' ? '用户' : message.role === 'assistant' ? 'Assistant' : line(message.role);
  const attachments = (message.attachments || []).length
    ? `\n\n附件:\n${(message.attachments || []).map(item => `- ${line(item.name)} (${item.mediaType || 'unknown'}, ${item.sizeBytes ?? 0} bytes, \`${item.id}\`)`).join('\n')}`
    : '';
  return `### ${role} · ${message.createdAt || '时间未知'}\n\n${line(message.content) || '（无文本）'}${attachments}\n`;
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
export function buildSessionMarkdown(input: SessionExportInput): string {
  const ordered = collectIds(input.session, input.sessions, input.includeChildren);
  const header = `# EasyShell 会话导出\n\n`
    + `- 导出时间: ${input.exportedAt}\n`
    + `- 根会话: \`${input.session.id}\`\n`
    + `- 包含子会话: ${input.includeChildren ? '是' : '否'}\n`
    + `- 消息为当前活跃上下文；已回退内容仍保留在永久审计中，但不属于本次导出。\n\n`
    + `> 外部操作不会因导出或回退而撤销。\n\n`;
  const body = ordered.map((session, index) => {
    const messages = input.messages.get(session.id) || [];
    return `${sessionHeading(session, index === 0 ? 0 : 1)}`
      + (messages.length ? `\n${messages.map(messageBlock).join('\n')}` : '\n（无消息）\n');
  }).join('\n---\n\n');
  return header + body;
}

export function safeExportFilename(session: AiChatSession, exportedAt: string): string {
  const stamp = exportedAt.replace(/[-:]/g, '').replace(/\..*/, '').replace('T', '-');
  const title = (session.title || session.id).replace(/[\\/:*?"<>|\s]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 60);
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

export async function exportSessionMarkdown(sessionId: string, includeChildren: boolean): Promise<void> {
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
    buildSessionMarkdown({ session: root, sessions, messages, includeChildren, exportedAt }));
}
