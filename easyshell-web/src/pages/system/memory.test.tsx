import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import MemoryManagement from './memory';
import { getMemoryList } from '../../api/memory';
import type { AiSessionSummary, PageResponse } from '../../types';

vi.mock('../../api/memory', () => ({
  getMemoryList: vi.fn(),
  deleteMemory: vi.fn(),
  clearAllMemory: vi.fn(),
  triggerSummarization: vi.fn(),
}));
vi.mock('./config', () => ({ default: () => null }));
vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key: string, options?: { count?: number }) => key === 'memory.total'
      ? `total:${options?.count}`
      : key,
  }),
}));

globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

const summary = (id: number): AiSessionSummary => ({
  id,
  sessionId: `session-${id}`,
  userId: 1,
  summary: `summary ${id}`,
  keyOperations: '',
  hostsInvolved: 'host-a',
  servicesInvolved: '',
  outcome: 'SUCCESS',
  tags: 'ops,linux',
  embeddingId: '',
  createdAt: '2026-11-19T00:00:00',
  updatedAt: '2026-11-19T00:00:00',
});

const page = (): PageResponse<AiSessionSummary> => ({
  content: [summary(1)],
  totalElements: 25,
  totalPages: 3,
  size: 10,
  number: 0,
});

beforeEach(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  vi.mocked(getMemoryList).mockResolvedValue({ code: 200, data: page() } as never);
});

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

describe('memory management table', () => {
  it('renders a compact page with a single bottom pagination bar', async () => {
    render(<MemoryManagement />);
    await screen.findByText('summary 1');
    expect(getMemoryList).toHaveBeenCalledWith(0, 10);
    expect(screen.getAllByText('total:25')).toHaveLength(1);
    expect(screen.getAllByTitle('2')).toHaveLength(1);
    expect(screen.getAllByTitle('3')).toHaveLength(1);
  });

  it('requests the next page instead of loading every memory at once', async () => {
    render(<MemoryManagement />);
    await screen.findByText('summary 1');
    fireEvent.click(screen.getByText('2'));
    await waitFor(() => expect(getMemoryList).toHaveBeenLastCalledWith(1, 10));
  });

  it('keeps the newest page when an older request settles last', async () => {
    render(<MemoryManagement />);
    await screen.findByText('summary 1');
    let resolve!: (value: Awaited<ReturnType<typeof getMemoryList>>) => void;
    vi.mocked(getMemoryList).mockReturnValueOnce(new Promise(done => { resolve = done; }))
      .mockResolvedValueOnce({ code: 200, message: '', data: { ...page(), content: [summary(3)] } });
    fireEvent.click(screen.getByText('2'));
    await waitFor(() => expect(getMemoryList).toHaveBeenLastCalledWith(1, 10));
    fireEvent.click(screen.getByText('3'));
    await screen.findByText('summary 3');
    await act(async () => resolve({ code: 200, message: '', data: { ...page(), content: [summary(2)] } }));
    expect(screen.queryByText('summary 2')).toBeNull();
    expect(screen.getByText('summary 3')).toBeTruthy();
  });
});
