import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import SessionInfoPanel from './SessionInfoPanel';
import type { AiChatCompaction } from './types';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../api/usage', () => ({
  getActualUsage: vi.fn().mockResolvedValue({ code: 200, data: null }),
}));
vi.mock('../../../api/turnStats', () => ({
  getTurnStats: vi.fn().mockResolvedValue({ code: 200, data: null }),
}));
afterEach(cleanup);

const compaction: AiChatCompaction = {
  id: 3, sessionId: 'session', status: 'COMPLETED', reason: 'MANUAL',
  summary: 'Earlier context', keepFromMessageId: 4, coveredToMessageId: 3,
  provider: 'openai', model: 'gpt', tokensBefore: 1200, tokensAfter: 300, error: null,
  createdAt: '2026-11-27T10:00:00', updatedAt: '2026-11-27T10:00:01',
};

it('shows the read-only checkpoint status without a manual compaction action', () => {
  const view = render(<SessionInfoPanel sessionId="session" isStreaming={false}
    compaction={compaction} />);
  expect(screen.getByText('workspace.compaction.completedTitle')).toBeTruthy();
  expect(screen.getByText(/workspace\.compaction\.tokens/)).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'workspace.compaction.compact' })).toBeNull();
  expect(screen.queryByRole('button', { name: 'common.retry' })).toBeNull();

  view.rerender(<SessionInfoPanel sessionId="session" isStreaming={false}
    compaction={{ ...compaction, status: 'RUNNING', summary: null }} />);
  expect(screen.getByText('workspace.compaction.running')).toBeTruthy();
});

it('renders failed checkpoints without a retry action or hiding history controls', () => {
  render(<SessionInfoPanel sessionId="session" isStreaming={false}
    compaction={{ ...compaction, status: 'FAILED', error: 'provider timeout' }} />);
  expect(screen.getByText('workspace.compaction.failed')).toBeTruthy();
  expect(screen.getByText('provider timeout')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'common.retry' })).toBeNull();
});
