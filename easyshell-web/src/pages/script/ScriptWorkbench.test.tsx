import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message, Modal } from 'antd';
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom';
import ScriptWorkbench from './ScriptWorkbench';
import { createScript, getScript, updateScript } from '../../api/script';
import { getMarketScript } from '../../api/market';
vi.mock('../../api/script', () => ({ createScript: vi.fn(), getScript: vi.fn(), updateScript: vi.fn() }));
vi.mock('../../api/market', () => ({ getMarketScript: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('./ScriptAiPanel', () => ({ default: () => null }));
vi.mock('@uiw/react-codemirror', () => ({ default: ({ value, onChange, editable }: { value: string; onChange: (value: string) => void; editable: boolean }) => <textarea aria-label="Code" value={value} disabled={!editable} onChange={event => onChange(event.target.value)} /> }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
beforeEach(() => vi.resetAllMocks());
afterEach(async () => { cleanup(); await act(async () => { message.destroy(); Modal.destroyAll(); await new Promise(resolve => setTimeout(resolve, 350)); }); });
function show(path = '/script/new') {
  render(<MemoryRouter initialEntries={[path]}><Routes><Route path="/script/new" element={<ScriptWorkbench />} /><Route path="/script/edit/:id" element={<ScriptWorkbench />} /><Route path="/task" element={<div>Task destination</div>} /><Route path="/script" element={<div>Library destination</div>} /></Routes></MemoryRouter>);
}
it('resets a failed source when navigating to a plain new document', async () => {
  vi.mocked(getScript).mockResolvedValue({ code: 404 } as never);
  function Host() {
    const navigate = useNavigate();
    return <><button onClick={() => navigate('/script/new')}>Blank document</button><ScriptWorkbench /></>;
  }
  render(<MemoryRouter initialEntries={['/script/new?templateId=8']}><Routes><Route path="/script/new" element={<Host />} /></Routes></MemoryRouter>);
  await screen.findByRole('button', { name: 'common.retry' });
  fireEvent.click(screen.getByRole('button', { name: 'Blank document' }));
  await waitFor(() => expect(screen.queryByRole('button', { name: 'common.retry' })).toBeNull());
  expect((screen.getByPlaceholderText('script.scriptName') as HTMLInputElement).value).toBe('');
  expect((screen.getByLabelText('Code') as HTMLTextAreaElement).value).toBe('');
});
it('uses the returned persisted ID for Save and run, never navigation on failure', async () => {
  vi.mocked(createScript).mockResolvedValueOnce({ code: 500 } as never).mockResolvedValueOnce({ code: 200, data: { id: 42 } } as never);
  show();
  fireEvent.change(screen.getByPlaceholderText('script.scriptName'), { target: { value: 'Draft' } });
  fireEvent.change(screen.getByLabelText('Code'), { target: { value: 'echo ok' } });
  fireEvent.click(screen.getByRole('button', { name: 'script.saveAndRun' }));
  await screen.findByText('common.operationFailed');
  expect(screen.getByDisplayValue('Draft')).toBeTruthy();
  expect(screen.queryByText('Task destination')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'script.saveAndRun' }));
  expect(await screen.findByText('Task destination')).toBeTruthy();
  expect(createScript).toHaveBeenCalledTimes(2);
});
it('copies a template even when opened through the edit URL', async () => {
  vi.mocked(getScript).mockResolvedValue({ code: 200, data: { id: 8, name: 'Template', description: '', content: 'echo template', scriptType: 'bash', isTemplate: true } } as never);
  vi.mocked(createScript).mockResolvedValue({ code: 200, data: { id: 9 } } as never);
  show('/script/edit/8');
  await screen.findByDisplayValue('Template');
  fireEvent.click(screen.getByRole('button', { name: /common.save$/ }));
  await waitFor(() => expect(createScript).toHaveBeenCalledOnce());
  expect(updateScript).not.toHaveBeenCalled();
});

it('keeps the OS metadata when saving a marketplace copy', async () => {
  vi.mocked(getMarketScript).mockResolvedValue({
    name: 'Market runbook', description: '', content: 'df -h', scriptType: 'bash',
    supportedOS: ['Ubuntu', 'debian'],
  } as never);
  vi.mocked(createScript).mockResolvedValue({ code: 200, data: { id: 10 } } as never);
  show('/script/new?marketSlug=market-runbook');
  await screen.findByDisplayValue('Market runbook');
  fireEvent.click(screen.getByRole('button', { name: /common.save$/ }));
  await waitFor(() => expect(createScript).toHaveBeenCalledWith({
    name: 'Market runbook', description: '', content: 'df -h', scriptType: 'bash',
    supportedOS: ['ubuntu', 'debian'],
  }));
});
