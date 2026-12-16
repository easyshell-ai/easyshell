import { act, cleanup, renderHook } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { afterEach, expect, it, vi } from 'vitest';
import { getOpsConfigurationSession, runOpsPlan, type OpsPlan } from '../../api/aiOps';
import { useOpsPlanActions } from './opsPlanActions';

vi.mock('../../api/aiOps', () => ({ getOpsConfigurationSession: vi.fn(), getOpsPlan: vi.fn(), runOpsPlan: vi.fn() }));
vi.mock('../../hooks/useAiReadiness', () => ({ useAiReadiness: () => ({ readiness: null }) }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

const ok = <T>(data: T) => ({ code: 200, message: '', data });
const waiting = { sessionId: 'ops_config_auto_1_original', status: 'WAITING', runId: 'original' };
const cancelled = { ...waiting, status: 'CANCELLED', error: 'AI_OPS_PLAN_CHANGED' };
const plan: OpsPlan = {
  id: 4, version: 1, approvalRevision: 0, name: 'Disk usage', objective: 'Watch disk', targetType: 'agent', targetIds: ['a'],
  probeIds: [], enabled: true, autoConfigure: true, wakeEnabled: true, wakeVersion: 1,
  notifyCompleted: false, notifyChannels: [], configuration: waiting,
};
const context = { planId: plan.id, planName: plan.name, planDeleted: false };

function mount() {
  return renderHook(() => {
    const actions = useOpsPlanActions(false);
    const session = new URLSearchParams(useLocation().search).get('session');
    return { ...actions, session };
  }, { wrapper: MemoryRouter });
}

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

it('offers a restart after wake resumes but still opens the previous setup from history', async () => {
  const resumed = { ...plan, wakeVersion: 3, configuration: cancelled };
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok({ ...context, configuration: cancelled }));
  vi.mocked(runOpsPlan).mockResolvedValue(ok({ sessionId: 'ops_config_fresh', status: 'PENDING' }));
  const { result } = mount();
  expect(result.current.setupAction(resumed).label).toBe('aiOps.retrySetup');
  await act(() => result.current.openSetupSession(resumed));
  expect(result.current.session).toBe(waiting.sessionId);
  expect(runOpsPlan).not.toHaveBeenCalled();
  await act(() => result.current.run(resumed));
  expect(runOpsPlan).toHaveBeenCalledExactlyOnceWith(plan.id, plan.version);
  expect(result.current.session).toBe('ops_config_fresh');
});

it.each([cancelled, waiting])('rechecks stale Continue against a $status session outside the current scope', async configuration => {
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok({ ...context, configuration }));
  vi.mocked(runOpsPlan).mockResolvedValue(ok({ sessionId: 'ops_config_fresh', status: 'PENDING' }));
  const { result } = mount();
  await act(() => result.current.run(plan));
  expect(getOpsConfigurationSession).toHaveBeenCalledExactlyOnceWith(waiting.sessionId);
  expect(runOpsPlan).toHaveBeenCalledExactlyOnceWith(plan.id, plan.version);
  expect(result.current.session).toBe('ops_config_fresh');
});

it('continues an eligible explicit setup while wake is paused without starting another run', async () => {
  const configuration = { ...waiting, sessionId: 'ops_config_explicit' };
  const paused = { ...plan, wakeEnabled: false, wakeVersion: 2, configuration };
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok({ ...context, configuration, approvals: { version: 1, approvalRevision: 0, levels: [] } }));
  const { result } = mount();
  expect(result.current.setupAction(paused).label).toBe('aiOps.continueSetup');
  await act(() => result.current.run(paused));
  expect(result.current.session).toBe(configuration.sessionId);
  expect(runOpsPlan).not.toHaveBeenCalled();
});
