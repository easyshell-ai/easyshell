/**
 * A remediation script is never executed by the platform. The finding drawer puts the
 * reviewed script into sessionStorage and opens a terminal, where the user can still
 * inspect it and must press Enter themselves. No script text travels in the URL.
 */
export interface ManualTerminalDraft {
  agentId: string;
  title: string;
  content: string;
  createdAt: string;
}

const PREFIX = 'easyshell.manual-terminal-draft.';
/** React StrictMode may call a state initializer twice in development. */
const consumed = new Map<string, ManualTerminalDraft | null>();

function storage(): Storage | null {
  try {
    return typeof window === 'undefined' ? null : window.sessionStorage;
  } catch {
    return null;
  }
}

export function stageManualTerminalDraft(
  agentId: string,
  title: string,
  content: string,
): string | null {
  const target = storage();
  if (!target) return null;
  const token = crypto.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
  const draft: ManualTerminalDraft = {
    agentId,
    title,
    content: content.replace(/[\r\n]+$/, ''),
    createdAt: new Date().toISOString(),
  };
  try {
    target.setItem(`${PREFIX}${token}`, JSON.stringify(draft));
    return token;
  } catch {
    return null;
  }
}

export function takeManualTerminalDraft(
  agentId: string,
  token: string | null,
): ManualTerminalDraft | null {
  if (!token) return null;
  const target = storage();
  if (!target) return null;
  const cacheKey = `${agentId}:${token}`;
  if (consumed.has(cacheKey)) return consumed.get(cacheKey) ?? null;
  const key = `${PREFIX}${token}`;
  try {
    const raw = target.getItem(key);
    target.removeItem(key);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<ManualTerminalDraft>;
    if (
      parsed.agentId !== agentId ||
      typeof parsed.content !== 'string' ||
      !parsed.content.trim()
    ) {
      consumed.set(cacheKey, null);
      return null;
    }
    const draft: ManualTerminalDraft = {
      agentId,
      title: typeof parsed.title === 'string' ? parsed.title : '',
      content: parsed.content,
      createdAt: typeof parsed.createdAt === 'string' ? parsed.createdAt : '',
    };
    consumed.set(cacheKey, draft);
    return draft;
  } catch {
    target.removeItem(key);
    consumed.set(cacheKey, null);
    return null;
  }
}
