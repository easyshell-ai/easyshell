import { useCallback, useRef, useState } from 'react';
import { settledRun } from '../pages/ai/chat/chatLifecycle';
import type { ChatRunState } from '../pages/ai/chat/types';

const STORAGE_KEY = 'easyshell-chat-model-selection';
export type ReasoningEffort = '' | 'low' | 'medium' | 'high';
type Selection = { provider: string; model: string; reasoningEffort: ReasoningEffort };

function readSelection(): Selection {
  const defaults: Selection = { provider: 'default', model: '', reasoningEffort: '' };
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY);
    if (!raw) return defaults;
    const { provider, model, reasoningEffort } = JSON.parse(raw);
    return {
      provider: typeof provider === 'string' && provider.trim() ? provider.trim() : defaults.provider,
      model: typeof model === 'string' ? model.trim() : '',
      reasoningEffort: reasoningEffort === 'low' || reasoningEffort === 'medium' || reasoningEffort === 'high'
        ? reasoningEffort : '',
    };
  } catch { return defaults; }
}

/** Only a confirmed run can replace the last working model preference. */
export function useChatModelSelection() {
  const [selection, setSelection] = useState(readSelection);
  const confirmed = useRef(selection);
  const handleProviderChange = useCallback((provider: string) => {
    setSelection(previous => ({ ...previous, provider, model: '' }));
  }, []);
  const setModel = useCallback((model: string) => setSelection(previous => ({ ...previous, model })), []);
  const setReasoningEffort = useCallback((reasoningEffort: ReasoningEffort) => {
    setSelection(previous => ({ ...previous, reasoningEffort }));
  }, []);

  const settleModel = useCallback((accepted: boolean) => {
    if (selection === confirmed.current) return;
    if (!accepted) {
      // Object identity distinguishes a later A → B → A edit from the submitted A.
      const fallback = confirmed.current;
      setSelection(current => current === selection ? fallback : current);
      return;
    }
    confirmed.current = selection;
    try { window.localStorage.setItem(STORAGE_KEY, JSON.stringify(selection)); }
    catch { /* Storage is optional. Keep the confirmed selection in memory. */ }
  }, [selection]);

  const pending = useRef<{ sessionId: string; runId: string; settle: typeof settleModel } | null>(null);
  const clearModelRun = useCallback(() => { pending.current = null; }, []);
  const observeModelRun = useCallback((run: ChatRunState, submitted?: typeof settleModel) => {
    // Only a submission receipt can bind the captured selection. History and
    // resumed streams may finish that run but cannot nominate a selection.
    if (submitted) pending.current = { sessionId: run.sessionId, runId: run.runId, settle: submitted };
    const bound = pending.current;
    if (!bound || bound.sessionId !== run.sessionId || bound.runId !== run.runId || !settledRun(run)) return;
    pending.current = null;
    if (run.status === 'FAILED') bound.settle(false);
    if (run.status === 'COMPLETED' || run.status === 'WAITING_INPUT') bound.settle(true);
  }, []);

  return { ...selection, handleProviderChange, setModel, setReasoningEffort, settleModel, observeModelRun, clearModelRun };
}
