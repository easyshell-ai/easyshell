import { afterEach, describe, expect, it } from 'vitest';
import { stageManualTerminalDraft, takeManualTerminalDraft } from './manualTerminalDraft';

afterEach(() => window.sessionStorage.clear());

describe('manual terminal draft', () => {
  it('stores a reviewed script without a trailing newline and consumes it once', () => {
    const token = stageManualTerminalDraft('agent-1', 'Fix SSH', '#!/bin/bash\necho fix\n\n');
    expect(token).toBeTruthy();
    const draft = takeManualTerminalDraft('agent-1', token);
    expect(draft?.content).toBe('#!/bin/bash\necho fix');
    expect(window.sessionStorage.length).toBe(0);
    // A repeated read in the same page (StrictMode) still sees the same draft.
    expect(takeManualTerminalDraft('agent-1', token)?.content).toBe('#!/bin/bash\necho fix');
  });

  it('rejects a draft scoped to another host', () => {
    const token = stageManualTerminalDraft('agent-1', 'Fix SSH', 'echo fix');
    expect(takeManualTerminalDraft('agent-2', token)).toBeNull();
  });
});
