import type { AiChatMessage, AiChatSession } from '../types';

export function chatTitle(session: Pick<AiChatSession, 'title' | 'titlePending'> | undefined, fallback: string): string {
  return maskChatSecrets(session?.titlePending ? fallback : session?.title || fallback);
}

export function isOwnChatMessage(
  message: Pick<AiChatMessage, 'sessionId' | 'sourceSessionId'>,
  sessionId: string,
): boolean {
  return message.sessionId === sessionId && (!message.sourceSessionId || message.sourceSessionId === sessionId);
}

/** Best-effort display masking only. Never use to sanitize persisted or sent data. */
export function maskChatSecrets(content: string): string {
  return content
    // Include incomplete PEM blocks while streaming.
    .replace(/-----BEGIN ((?:[A-Z0-9]+ )*PRIVATE KEY)-----[\s\S]*?(?:-----END \1-----|$)/g, '[***]')
    .replace(/\bssh:\/\/[^\s/@]+:[^\s/@]+@/gi, 'ssh://***:***@')
    .replace(/(["']?(?:password|passwd|pwd|密码|口令|(?:access[_-]?|auth[_-]?|api[_-]?|refresh[_-]?|secret[_-]?)?token|api[_-]?key|secret[_-]?key|private[_-]?key)["']?\s*(?:\*\*)?\s*[:=：]\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;，；。}\]<>`]+)/gi, '$1***')
    .replace(/(\bAuthorization\s*:\s*(?:Bearer|Basic)\s+)[^\s"'<>`]+/gi, '$1***')
    .replace(/\b(?:sk-[A-Za-z0-9_-]{12,}|gh[pousr]_[A-Za-z0-9]{16,})\b/g, '***');
}
