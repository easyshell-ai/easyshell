const DRAFT_KEY = 'easyshell.chat.draft';
const LEGACY_PREFIX = 'easyshell.chat.draft:';

export function readChatDraft(): string {
  try {
    return localStorage.getItem(DRAFT_KEY) || '';
  } catch {
    return '';
  }
}

export function writeChatDraft(value: string): void {
  try {
    if (!value) localStorage.removeItem(DRAFT_KEY);
    else localStorage.setItem(DRAFT_KEY, value.slice(0, 32_000));
  } catch {
    // A full or unavailable storage must not break typing.
  }
}

/** The composer draft belongs to the signed-in account; drop it when the session epoch changes. */
export function clearChatDrafts(): void {
  try {
    localStorage.removeItem(DRAFT_KEY);
    for (let index = localStorage.length - 1; index >= 0; index -= 1) {
      const key = localStorage.key(index);
      if (key?.startsWith(LEGACY_PREFIX)) localStorage.removeItem(key);
    }
  } catch {
    // Ignore unavailable storage.
  }
}
