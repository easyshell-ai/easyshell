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

it.each([cancelled, waiting, { ...waiting, status: 'UNKNOWN' }])('opens only the original $status session on stale Continue', async configuration => {
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok({ ...context, configuration }));
  const { result } = mount();
  expect(result.current.setupAction(plan).label).toBe('aiOps.continueSetup');
  await act(() => result.current.run(plan));
  expect(getOpsConfigurationSession).toHaveBeenCalledExactlyOnceWith(waiting.sessionId);
  expect(runOpsPlan).not.toHaveBeenCalled();
  expect(result.current.session).toBe(waiting.sessionId);
});

it.each(['WAITING', 'UNKNOWN'])('blocks a %s plan without a session reference', async status => {
  const unverified = { ...plan, configuration: null, status };
  const { result } = mount();
  expect(result.current.setupAction(unverified).blocked).toBe('aiOps.referenceUnavailable');
  await act(() => result.current.run(unverified));
  expect(getOpsConfigurationSession).not.toHaveBeenCalled();
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it.each([
  { ...context, planId: plan.id + 1, configuration: waiting },
  { ...context, planDeleted: true, configuration: waiting },
  { ...context, configuration: { ...waiting, sessionId: 'another-session' } },
])('rejects an unverified Continue receipt without starting a replacement ($planId, $planDeleted, $configuration.sessionId)', async receipt => {
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok(receipt));
  const { result } = mount();
  await act(() => result.current.run(plan));
  expect(result.current.error).toBe('aiOps.referenceUnavailable');
  expect(result.current.session).toBeNull();
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('retries only the original read after a failed Continue lookup', async () => {
  vi.mocked(getOpsConfigurationSession).mockRejectedValueOnce(new Error('Offline'))
    .mockResolvedValueOnce(ok({ ...context, configuration: cancelled }));
  const { result } = mount();
  await act(() => result.current.run(plan));
  expect(result.current.error).toBe('common.requestFailed');
  expect(result.current.session).toBeNull();
  await act(() => result.current.run(plan));
  expect(getOpsConfigurationSession).toHaveBeenCalledTimes(2);
  expect(result.current.session).toBe(waiting.sessionId);
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('starts a manual setup once for concurrent clicks and opens the returned session', async () => {
  const manual = { ...plan, configuration: null, autoConfigure: false, wakeEnabled: false };
  vi.mocked(runOpsPlan).mockResolvedValue(ok({ sessionId: 'manual-session', status: 'PENDING' }));
  const { result } = mount();
  expect(result.current.setupAction(manual).label).toBe('aiOps.aiSetup');
  await act(async () => {
    await Promise.all([result.current.run(manual), result.current.run(manual)]);
  });
  expect(runOpsPlan).toHaveBeenCalledExactlyOnceWith(plan.id, plan.version);
  expect(getOpsConfigurationSession).not.toHaveBeenCalled();
  expect(result.current.session).toBe('manual-session');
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
