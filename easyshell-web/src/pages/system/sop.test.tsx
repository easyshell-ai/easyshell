import { afterEach, beforeAll, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import i18next from 'i18next';
import { initReactI18next } from 'react-i18next';
import enUS from '../../i18n/locales/en-US.json';
import { getSopList, updateSop } from '../../api/sop';
import SopSettings from './sop';

vi.mock('../../api/sop', () => ({ getSopList: vi.fn(), updateSop: vi.fn() }));
vi.mock('../../api/ai', () => ({
  getAiReadiness: async () => ({ code: 200, data: { sopReady: true, embeddingReady: true } }),
}));
vi.mock('./config', () => ({ default: () => null }));

const procedure = {
  id: 17, title: 'Check disk', description: 'Read usage', category: 'disk', triggerPattern: 'usage',
  stepsJson: 'legacy text', enabled: true, confidence: 0.8, totalCount: 2, createdAt: '', updatedAt: '',
};

beforeAll(async () => {
  await i18next.use(initReactI18next).init({ resources: { en: { translation: enUS } }, lng: 'en' });
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({
    matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {},
  }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getSopList).mockResolvedValue({
    code: 200, message: '', data: { content: [procedure], totalElements: 1, totalPages: 1, size: 20, number: 0 },
  });
  vi.mocked(updateSop).mockResolvedValue({ code: 200, message: '', data: procedure });
});
afterEach(cleanup);

async function openEditor() {
  render(<SopSettings />);
  fireEvent.click(await screen.findByRole('button', { name: enUS.common.edit }));
  return within(await screen.findByRole('dialog'));
}

it('allows metadata edits on legacy SOPs without rewriting their steps', async () => {
  const editor = await openEditor();
  fireEvent.change(editor.getByLabelText(enUS.sop.field.title), { target: { value: 'Inspect disk' } });
  fireEvent.click(editor.getByRole('button', { name: enUS.common.save }));
  await waitFor(() => expect(updateSop).toHaveBeenCalledWith(17, {
    title: 'Inspect disk', stepsJson: procedure.stepsJson, enabled: true, description: procedure.description,
    category: procedure.category, triggerPattern: procedure.triggerPattern,
  }));
});

it('links JSON errors and preserves the submitted steps across a failed save and retry', async () => {
  let fail!: (error: Error) => void;
  vi.mocked(updateSop).mockReturnValueOnce(new Promise((_, reject) => { fail = reject; }));
  const editor = await openEditor();
  const steps = editor.getByLabelText<HTMLTextAreaElement>(enUS.sop.field.stepsJson);
  const save = editor.getByRole('button', { name: enUS.common.save });
  fireEvent.change(steps, { target: { value: '[{' } });
  fireEvent.click(save);
  await waitFor(() => expect(document.getElementById(steps.getAttribute('aria-describedby')!)?.textContent).toContain('JSON'));
  expect(steps.getAttribute('aria-invalid')).toBe('true');
  expect(updateSop).not.toHaveBeenCalled();

  const envelope = '{"steps":[{"description":"Inspect"}],"estimated_risk":"LOW"}';
  fireEvent.change(steps, { target: { value: envelope } });
  act(() => { fireEvent.click(save); fireEvent.click(save); });
  await waitFor(() => expect(steps.disabled).toBe(true));
  expect(updateSop).toHaveBeenCalledTimes(1);
  expect(editor.getByRole<HTMLButtonElement>('switch').disabled).toBe(true);
  expect(editor.getByRole<HTMLButtonElement>('button', { name: enUS.common.cancel }).disabled).toBe(true);
  await act(async () => fail(new Error('offline')));
  expect(steps.value).toBe(envelope);
  expect(steps.disabled).toBe(false);
  fireEvent.change(steps, { target: { value: '["Inspect"]' } });
  fireEvent.click(save);
  await waitFor(() => expect(updateSop).toHaveBeenLastCalledWith(17, expect.objectContaining({ stepsJson: '["Inspect"]' })));
});
