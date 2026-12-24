import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message } from 'antd';
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom';
import ScriptWorkbench from './ScriptWorkbench';
import { createScript, generateScript, getScript, updateScript } from '../../api/script';
import { getMarketScript } from '../../api/market';
vi.mock('../../api/script', () => ({ createScript: vi.fn(), getScript: vi.fn(), updateScript: vi.fn(), generateScript: vi.fn() }));
vi.mock('../../api/market', () => ({ getMarketScript: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key, i18n: { language: 'en-US' } }) }));
vi.mock('@uiw/react-codemirror', () => ({ default: ({ value, onChange, editable }: { value: string; onChange?: (value: string) => void; editable: boolean }) => onChange
  ? <textarea aria-label="Code" value={value} disabled={!editable} onChange={event => onChange(event.target.value)} />
  : <pre data-testid="preview">{value}</pre> }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
beforeEach(() => {
  vi.resetAllMocks();
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.spyOn(message, 'success').mockImplementation(vi.fn());
  vi.spyOn(message, 'error').mockImplementation(vi.fn());
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});
function show(path = '/script/new') {
  render(<MemoryRouter initialEntries={[path]}><Routes><Route path="/script/new" element={<ScriptWorkbench />} /><Route path="/script/edit/:id" element={<ScriptWorkbench />} /><Route path="/task" element={<div>Task destination</div>} /><Route path="/script" element={<div>Library destination</div>} /></Routes></MemoryRouter>);
}

const result = { name: 'AI name', description: 'AI description', content: '  [ true ]\r\n\t# ===SCRIPT_NAME===\n\n', summary: 'Updated' };
function generate() {
  const controller = new AbortController();
  vi.mocked(generateScript).mockReturnValueOnce(controller);
  fireEvent.change(screen.getByPlaceholderText('script.ai.modifyPlaceholder'), { target: { value: 'Change this' } });
  fireEvent.click(screen.getByText('script.ai.generate'));
  const [request, finish] = vi.mocked(generateScript).mock.calls.at(-1)!;
  return { controller, request, finish: () => act(() => finish({ type: 'DONE', result })) };
}

it('copies the exact generated draft only on Apply, with success once and no implicit save', async () => {
  const original = '   [ false ]\n\n';
  show();
  fireEvent.change(screen.getByLabelText('Code'), { target: { value: original } });
  const proposal = generate();
  expect(proposal.request.existingScript).toBe(original);
  proposal.finish();
  expect(screen.getByTestId('preview').textContent).toBe(result.content);
  expect((screen.getByLabelText('Code') as HTMLTextAreaElement).value).toBe(original);
  fireEvent.click(screen.getByText('script.ai.apply'));
  expect(message.success).toHaveBeenCalledExactlyOnceWith('script.ai.applySuccess');
  expect(screen.getByText('script.ai.applied').closest('button')?.disabled).toBe(true);
  expect(createScript).not.toHaveBeenCalled();
  expect(updateScript).not.toHaveBeenCalled();
  vi.mocked(createScript).mockResolvedValue({ code: 200, data: { id: 42 } } as never);
  fireEvent.click(screen.getByRole('button', { name: /common.save$/ }));
  expect(createScript).toHaveBeenCalledExactlyOnceWith({ name: result.name, description: result.description, content: result.content, scriptType: 'bash', supportedOS: [] });
  expect(await screen.findByText('Library destination')).toBeTruthy();
});

it('invalidates previews across metadata edit and undo, and blocks Apply while saving', async () => {
  show();
  const name = screen.getByLabelText('script.scriptName');
  fireEvent.change(name, { target: { value: 'First' } });
  fireEvent.change(screen.getByLabelText('Code'), { target: { value: 'original' } });
  generate().finish();
  fireEvent.change(name, { target: { value: 'Edit' } });
  fireEvent.change(name, { target: { value: 'First' } });
  expect(screen.queryByText('script.ai.apply')).toBeNull();
  generate().finish();
  let rejectSave!: () => void;
  vi.mocked(createScript).mockReturnValue(new Promise((_, reject) => { rejectSave = reject; }));
  fireEvent.click(screen.getByRole('button', { name: /common.save$/ }));
  const apply = screen.getByText('script.ai.apply').closest('button')!;
  expect(apply.disabled).toBe(true);
  fireEvent.click(apply);
  await act(async () => rejectSave());
  expect(screen.getByDisplayValue('First')).toBeTruthy();
  expect(screen.getByDisplayValue('original')).toBeTruthy();
  expect(message.success).not.toHaveBeenCalled();
});

it('cancels old requests and clears previews across documents with identical editor contents', async () => {
  vi.mocked(getScript).mockImplementation(async id => ({ code: 200, data: { id, name: 'Same', description: '', content: 'same', scriptType: 'shell' } } as never));
  function Host() {
    const navigate = useNavigate();
    return <><button onClick={() => navigate('/script/edit/2')}>Switch</button><ScriptWorkbench /></>;
  }
  render(<MemoryRouter initialEntries={['/script/edit/1']}><Routes><Route path="/script/edit/:id" element={<Host />} /></Routes></MemoryRouter>);
  await screen.findByDisplayValue('Same');
  const first = generate();
  fireEvent.click(screen.getByText('Switch'));
  await screen.findByDisplayValue('Same');
  expect(first.controller.signal.aborted).toBe(true);
  first.finish();
  expect(screen.queryByText('script.ai.apply')).toBeNull();
  generate().finish();
  expect(screen.getByText('script.ai.apply')).toBeTruthy();
  fireEvent.click(screen.getByText('Switch'));
  await screen.findByDisplayValue('Same');
  expect(screen.queryByText('script.ai.apply')).toBeNull();
});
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
  expect((screen.getByLabelText('script.scriptName') as HTMLInputElement).value).toBe('');
  expect((screen.getByLabelText('Code') as HTMLTextAreaElement).value).toBe('');
});
it('uses the returned persisted ID for Save and run, never navigation on failure', async () => {
  vi.mocked(createScript).mockResolvedValueOnce({ code: 500 } as never).mockResolvedValueOnce({ code: 200, data: { id: 42 } } as never);
  show();
  fireEvent.change(screen.getByLabelText('script.scriptName'), { target: { value: 'Draft' } });
  fireEvent.change(screen.getByLabelText('Code'), { target: { value: 'echo ok' } });
  fireEvent.click(screen.getByRole('button', { name: 'script.saveAndRun' }));
  await waitFor(() => expect(message.error).toHaveBeenCalledWith('common.operationFailed'));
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
  expect(await screen.findByDisplayValue('Market runbook')).toBe(screen.getByRole('textbox', { name: 'script.scriptName' }));
  expect(screen.getByRole('textbox', { name: 'script.description' })).toBeTruthy();
  expect(screen.getByRole('combobox', { name: 'script.scriptType' })).toBeTruthy();
  expect(screen.getByRole('combobox', { name: 'script.osOptional' })).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: /common.save$/ }));
  await waitFor(() => expect(createScript).toHaveBeenCalledWith({
    name: 'Market runbook', description: '', content: 'df -h', scriptType: 'bash',
    supportedOS: ['ubuntu', 'debian'],
  }));
});
