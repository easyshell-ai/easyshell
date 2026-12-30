import { act, renderHook } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { saveOpsApprovals } from '../../api/aiOps';
import { usePlanApprovalSave } from './usePlanApprovalSave';

vi.mock('../../api/aiOps', () => ({ saveOpsApprovals: vi.fn() }));
vi.mock('../../api/request', () => ({ getSessionEpoch: () => 1 }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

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
