import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, render, waitFor } from '@testing-library/react';
import AiScheduled from './scheduled';
import {
  getAiConfig,
  getScheduledTasks,
  getTemplates,
} from '../../api/ai';
import { getHostList } from '../../api/host';
import { getClusterList } from '../../api/cluster';
import { getTagList } from '../../api/tag';
import { getScriptList } from '../../api/script';
import { getUserDirectory, getUserList } from '../../api/system';
import { getMe } from '../../api/auth';

vi.mock('../../api/ai', () => ({
  getScheduledTasks: vi.fn(),
  createScheduledTask: vi.fn(),
  updateScheduledTask: vi.fn(),
  rebindScheduledExecutionAccount: vi.fn(),
  deleteScheduledTask: vi.fn(),
  enableScheduledTask: vi.fn(),
  disableScheduledTask: vi.fn(),
  runScheduledTask: vi.fn(),
  getTemplates: vi.fn(),
  getAiConfig: vi.fn(),
  getScheduledOccurrences: vi.fn(),
}));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn() }));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn() }));
vi.mock('../../api/script', () => ({ getScriptList: vi.fn() }));
vi.mock('../../api/system', () => ({ getUserDirectory: vi.fn(), getUserList: vi.fn() }));
vi.mock('../../api/auth', () => ({ getMe: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('@uiw/react-codemirror', () => ({ default: () => null }));
vi.mock('react-js-cron', () => ({ Cron: () => null }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

describe('scheduled task execution accounts', () => {
  it('uses the active user directory instead of the account-administration list', async () => {
    vi.mocked(getScheduledTasks).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getTemplates).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getAiConfig).mockResolvedValue({ code: 200, data: { channels: {} } } as never);
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getTagList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getUserDirectory).mockResolvedValue({
      code: 200,
      message: '',
      data: [{ id: 7, username: 'scheduler-account', status: 1 }],
    } as never);
    vi.mocked(getMe).mockResolvedValue({ code: 200, message: '', data: { id: 7 } } as never);

    render(<AiScheduled />);

    await waitFor(() => expect(getUserDirectory).toHaveBeenCalled());
    expect(getUserList).not.toHaveBeenCalled();
  });
});
