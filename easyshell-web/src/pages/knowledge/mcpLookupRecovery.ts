import { subscribeSessionEpoch } from '../../api/request';

const LOOKUP_PREFIX = 'easyshell-mcp-lookup:';

function storageKey(extensionId: string, toolName: string) {
  return LOOKUP_PREFIX + JSON.stringify([extensionId, toolName]);
}

export function pendingLookup(extensionId: string, toolName: string) {
  try {
    const id = sessionStorage.getItem(storageKey(extensionId, toolName));
    return id && /^[0-9a-f-]{36}$/i.test(id) ? id : null;
  } catch {
    return null;
  }
}

export function rememberLookup(extensionId: string, toolName: string, requestId: string) {
  sessionStorage.setItem(storageKey(extensionId, toolName), requestId);
}

export function forgetLookup(extensionId: string, toolName: string, requestId: string) {
  const key = storageKey(extensionId, toolName);
  if (sessionStorage.getItem(key) === requestId) sessionStorage.removeItem(key);
}

subscribeSessionEpoch(() => {
  try {
    for (let index = sessionStorage.length - 1; index >= 0; index--) {
      const key = sessionStorage.key(index);
      if (key?.startsWith(LOOKUP_PREFIX)) sessionStorage.removeItem(key);
    }
  } catch { /* Storage policy must not interrupt account changes. */ }
});
