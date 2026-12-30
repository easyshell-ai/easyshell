import { act, renderHook } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { saveOpsApprovals } from '../../api/aiOps';
import { usePlanApprovalSave } from './usePlanApprovalSave';

vi.mock('../../api/aiOps', () => ({ saveOpsApprovals: vi.fn() }));
vi.mock('../../api/request', () => ({ getSessionEpoch: () => 1 }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

it('does not carry a locally closed grant into another visit to the same plan', async () => {
  const settings = { version: 2, approvalRevision: 3, levels: ['HIGH'] as 'HIGH'[], incidentScriptLevels: ['HIGH'] as 'HIGH'[] };
  const off = { ...settings, approvalRevision: 4, levels: [], incidentScriptLevels: [] };
  const visit = { sessionId: 'config' };
  const plan = { planId: 1, settings, reload: vi.fn() };
  const view = renderHook(props => usePlanApprovalSave(props.plan, props.visit), { initialProps: { plan, visit } });
  vi.mocked(saveOpsApprovals).mockResolvedValueOnce({ code: 200, message: '', data: off });
  await act(() => view.result.current.save([]));
  const closed = { ...plan, settings: off };
  view.rerender({ plan: closed, visit });
  expect(view.result.current.restore).toEqual(settings);
  view.rerender({ plan: closed, visit: { sessionId: 'incident' } });
  expect(view.result.current.restore).toBeUndefined();
  view.rerender({ plan: closed, visit: { ...visit } });
  expect(view.result.current.restore).toBeUndefined();
  view.unmount();
});

it('only restores high risk on the exact revision disabled in this view', async () => {
  const grants: 'HIGH'[] = ['HIGH'];
  const plan = (revision: number, levels: 'HIGH'[]) => ({ planId: 5, reload: vi.fn(),
    settings: { version: 2, approvalRevision: revision, levels, incidentScriptLevels: levels } });
  const view = renderHook(usePlanApprovalSave, { initialProps: plan(2, grants) });
  view.rerender(plan(3, []));
  expect(view.result.current.restore).toBeUndefined();
  view.rerender(plan(4, grants));
  vi.mocked(saveOpsApprovals).mockResolvedValueOnce({ code: 200, message: '', data: plan(5, []).settings });
  await act(() => view.result.current.save([]));
  view.rerender(plan(5, []));
  expect(view.result.current.restore?.incidentScriptLevels).toEqual(['HIGH']);
  view.rerender(plan(7, []));
  expect(view.result.current.restore).toBeUndefined();
  view.unmount();
});

it('keeps separate in-flight saves and does not add script permission to retained legacy risks', async () => {
  const settings = { version: 2, approvalRevision: 3, levels: ['MEDIUM', 'HIGH'] as ('MEDIUM' | 'HIGH')[], incidentScriptLevels: [] };
  const a = { planId: 1, settings, reload: vi.fn() };
  const b = { ...a, planId: 2, reload: vi.fn() };
  const response = { code: 200, message: '', data: settings };
  let done!: () => void;
  vi.mocked(saveOpsApprovals).mockReturnValueOnce(new Promise(resolve => { done = () => resolve(response); }))
    .mockResolvedValueOnce(response);
  const view = renderHook(usePlanApprovalSave, { initialProps: a });
  let first!: Promise<void>;
  act(() => { first = view.result.current.save(['HIGH']); });
  expect(view.result.current.disabled).toBe(true);
  view.rerender(b);
  expect(view.result.current.disabled).toBe(false);
  await act(() => view.result.current.save(['LOW', 'HIGH']));
  expect(saveOpsApprovals).toHaveBeenLastCalledWith(2, { ...settings, levels: ['LOW', 'HIGH'], incidentScriptLevels: ['LOW'] });
  await act(async () => { done(); await first; });
  expect(b.reload).toHaveBeenCalledOnce();
  expect(a.reload).not.toHaveBeenCalled();
  view.rerender(a);
  expect(view.result.current.disabled).toBe(false);
  view.unmount();
});
