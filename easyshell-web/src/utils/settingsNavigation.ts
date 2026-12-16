/** Opens the in-app settings dialog without leaving the current workspace. */
export type SettingsCategory = 'general' | 'ai' | 'agents' | 'security' | 'channels' | 'system' | 'advanced' | 'memory' | 'usage' | 'storage';

export const OPEN_SETTINGS_EVENT = 'easyshell:open-settings';

export function requestSettings(category: SettingsCategory = 'general'): void {
  try {
    const url = new URL(window.location.href);
    url.searchParams.set('settings', category);
    window.history.replaceState(window.history.state, '', url.toString());
  } catch {
    // The event still opens settings when history is unavailable.
  }
  window.dispatchEvent(new CustomEvent(OPEN_SETTINGS_EVENT, { detail: { category } }));
}

/** Fired when provider connections or model defaults change, so chat can re-check readiness. */
export const AI_READINESS_CHANGED_EVENT = 'easyshell:ai-readiness-changed';

export function notifyAiReadinessChanged(): void {
  window.dispatchEvent(new Event(AI_READINESS_CHANGED_EVENT));
}
