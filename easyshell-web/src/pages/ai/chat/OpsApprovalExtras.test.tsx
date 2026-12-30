import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { OpsChatPolicy } from './opsChatPolicy';
import OpsApprovalExtras from './OpsApprovalExtras';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

it('extends only the reviewed script level on a pre-upgrade plan', () => {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  const save = vi.fn();
  render(<OpsChatPolicy.Provider value={{ sessionId: 's', planId: 6, save, disabled: false,
    settings: { version: 1, approvalRevision: 8, levels: ['MEDIUM', 'HIGH'], incidentScriptLevels: [] } }}>
    <OpsApprovalExtras loading={false}
      approval={{ opsSession: 'INCIDENT', source: 'ai_auto', riskLevel: 'MEDIUM', sessionId: 's' }}
      reviewScript={ready => <button onClick={() => ready(true)}>Loaded</button>} />
  </OpsChatPolicy.Provider>);
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.allowPlanRisk' }));
  fireEvent.click(screen.getByText('Loaded'));
  fireEvent.click(screen.getByRole('button', { name: 'common.confirm' }));
  expect(save).toHaveBeenCalledExactlyOnceWith(['MEDIUM', 'HIGH'], ['MEDIUM']);
});

it('reviews the plan risk separately from repair reuse and discards the review if the policy changes', () => {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  const save = vi.fn();
  const repair = vi.fn();
  const view = (sessionId: string, revision: number, riskLevel = 'MEDIUM') =>
    <OpsChatPolicy.Provider value={{ sessionId, planId: 14, save, disabled: false,
      settings: { version: 1, approvalRevision: revision, levels: ['LOW'], incidentScriptLevels: ['LOW'] } }}>
      <OpsApprovalExtras loading={false} onAlwaysApprove={repair}
        approval={{ opsSession: 'INCIDENT', source: 'ai_auto', riskLevel, sessionId: 'current' }}
        reviewScript={ready => <button onClick={() => ready(true)}>Loaded</button>} />
    </OpsChatPolicy.Provider>;
  const page = render(view('other', 1));
  expect(screen.queryByRole('button')).toBeNull();
  page.rerender(view('current', 1, 'LOW'));
  expect(screen.queryByRole('button')).toBeNull();
  expect(screen.getByRole('status').textContent).toBe('aiOps.planRiskEnabled');
  page.rerender(view('current', 1));
  const open = () => fireEvent.click(screen.getByRole('button', { name: 'aiOps.allowPlanRisk' }));
  open();
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'common.confirm' }).disabled).toBe(true);
  fireEvent.click(screen.getByText('Loaded'));
  page.rerender(view('current', 2));
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(save).not.toHaveBeenCalled();
  open();
  fireEvent.click(screen.getByText('Loaded'));
  fireEvent.click(screen.getByRole('button', { name: 'common.confirm' }));
  expect(save).toHaveBeenCalledExactlyOnceWith(['LOW', 'MEDIUM'], ['LOW', 'MEDIUM']);
  expect(repair).not.toHaveBeenCalled();
});
