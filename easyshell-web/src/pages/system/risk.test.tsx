import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { assessRisk, getRiskRules, saveRiskRules } from '../../api/ai';
import RiskSettings from './risk';

vi.mock('../../api/ai', () => ({ getRiskRules: vi.fn(), saveRiskRules: vi.fn(), assessRisk: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

afterEach(cleanup);

it('blocks empty policy writes after a failed read while keeping script assessment available', async () => {
  vi.mocked(getRiskRules).mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce({ code: 200, data: { bannedCommands: ['blocked-command'] } } as never);
  render(<RiskSettings />);
  await screen.findByText('risk.fetchError');
  const save = screen.getByRole('button', { name: /risk.saveRules$/ }) as HTMLButtonElement;
  expect(save.disabled).toBe(true);
  fireEvent.click(save);
  expect(saveRiskRules).not.toHaveBeenCalled();

  const script = screen.getByLabelText('risk.scriptAssess.title');
  fireEvent.click(screen.getByRole('button', { name: /risk.scriptAssess.button$/ }));
  expect(assessRisk).not.toHaveBeenCalled();
  expect(script.getAttribute('aria-describedby')).toBe(screen.getByText('risk.scriptRequired').id);
  fireEvent.change(script, { target: { value: 'uptime' } });
  expect(script.getAttribute('aria-invalid')).toBe('false');

  fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  await screen.findByText('blocked-command');
  expect(screen.getByDisplayValue('uptime')).toBeTruthy();
  expect((screen.getByRole('button', { name: /risk.saveRules$/ }) as HTMLButtonElement).disabled).toBe(false);
});
