import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import AuditPage from './index';
import { getAuditLogList, getAuditStats } from '../../api/audit';
vi.mock('../../api/audit', () => ({ getAuditLogList: vi.fn(), getAuditStats: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
afterEach(cleanup);
it('preserves unknown action/result labels and links only known resource identities', async () => {
  vi.mocked(getAuditStats).mockResolvedValue({ code: 200, data: {
    total: 0, success: 0, failed: 0, today: 0, uniqueUsers: 0, topActions: [], topResources: [],
  } } as never);
  vi.mocked(getAuditLogList).mockResolvedValue({ code: 200, data: { content: [
    { id: 1, action: 'NEW_ACTION', resourceType: 'task', resourceId: 'task-123', result: 'uncertain' },
    { id: 2, action: 'OTHER', resourceType: 'workflow_approval', resourceId: 'approval-123', result: 'cancelled' },
  ], totalElements: 2 } } as never);
  render(<MemoryRouter><AuditPage /></MemoryRouter>);
  expect(await screen.findByText('new action')).toBeTruthy();
  expect(screen.getByText('uncertain')).toBeTruthy();
  expect(screen.getByRole('link', { name: 'task-123' }).getAttribute('href')).toBe('/task?taskId=task-123');
  expect(screen.queryByRole('link', { name: 'approval-123' })).toBeNull();
});
