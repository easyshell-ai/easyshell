import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import ContextCompactionNotice from './ContextCompactionNotice';
import type { AiChatCompaction } from './types';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key: string, options?: Record<string, unknown>) => options
      ? `${key}:${Object.values(options).join('→')}`
      : key,
    i18n: { language: 'en-US' },
  }),
}));
afterEach(cleanup);

function compaction(overrides: Partial<AiChatCompaction> = {}): AiChatCompaction {
  return {
    id: 7, sessionId: 'session', status: 'COMPLETED', reason: 'MANUAL',
    summary: 'Earlier work\npassword=secret-value', keepFromMessageId: 4, coveredToMessageId: 3,
    provider: 'openai', model: 'gpt', tokensBefore: 1200, tokensAfter: 300, error: null,
    createdAt: '2026-11-27T10:00:00', updatedAt: '2026-11-27T10:00:01', ...overrides,
  };
}

it('shows a quiet completed checkpoint with preview, tokens and collapsible summary', () => {
  const view = render(<ContextCompactionNotice compaction={compaction()} />);
  expect(screen.getByText('workspace.compaction.completedTitle')).toBeTruthy();
  expect(screen.getByText(/workspace\.compaction\.tokens:1,200→300/)).toBeTruthy();
  const toggle = screen.getByRole('button', { name: 'workspace.compaction.showSummary' });
  const preview = view.container.querySelector('.workspace-compaction-preview');
  expect(preview?.textContent).toContain('Earlier work');
  expect(preview?.textContent).toContain('password=***');
  expect(screen.queryByText('secret-value')).toBeNull();

  fireEvent.click(toggle);
  expect(screen.getByRole('button', { name: 'workspace.compaction.hideSummary' })).toBeTruthy();
  const summary = view.container.querySelector('.workspace-compaction-summary');
  expect(summary?.textContent).toContain('Earlier work');
  expect(summary?.textContent).toContain('password=***');
  expect(summary?.textContent).not.toContain('secret-value');

  fireEvent.click(screen.getByRole('button', { name: 'workspace.compaction.hideSummary' }));
  expect(view.container.querySelector('.workspace-compaction-summary')).toBeNull();
  expect(view.container.querySelector('.workspace-compaction-preview')?.textContent).toContain('Earlier work');
});

it('shows running and failed states without offering a manual retry', () => {
  const view = render(<ContextCompactionNotice compaction={compaction({ status: 'RUNNING', summary: null })} />);
  expect(screen.getByText('workspace.compaction.running')).toBeTruthy();
  expect(view.container.querySelector('.workspace-compaction-notice')?.getAttribute('data-status')).toBe('running');

  view.rerender(<ContextCompactionNotice compaction={compaction({ status: 'FAILED', error: 'provider timeout' })} />);
  expect(screen.getByText('workspace.compaction.failed')).toBeTruthy();
  expect(screen.getByText('provider timeout')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'common.retry' })).toBeNull();
});
