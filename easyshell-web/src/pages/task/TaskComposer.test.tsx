import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, isInaccessible, render, screen, waitFor } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createInstance } from 'i18next';
import TaskComposer from './TaskComposer';
import en from '../../i18n/locales/en-US.json';
import { getScript, getScriptList, getScriptParameters } from '../../api/script';
import { getHostList } from '../../api/host';
import { getClusterList } from '../../api/cluster';
import { getTagList } from '../../api/tag';
import { createTask, submitTaskForApproval } from '../../api/task';
import { clearSession } from '../../api/request';
import { Form, Modal } from 'antd';
vi.mock('../../api/script', () => ({ getScript: vi.fn(), getScriptList: vi.fn(), getScriptParameters: vi.fn() }));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn() }));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn() }));
vi.mock('../../api/task', () => ({ createTask: vi.fn(), submitTaskForApproval: vi.fn() }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: en } } });
const script = { id: 1, name: 'Saved script', content: 'echo {{value}}', scriptType: 'bash', version: 2 };
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [script] } as never);
  vi.mocked(getScript).mockResolvedValue({ code: 200, data: script } as never);
  vi.mocked(getScriptParameters).mockResolvedValue({ code: 200, data: ['value'] } as never);
  vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'h', hostname: 'Host', ip: '1', status: 1 }] } as never);
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getTagList).mockResolvedValue({ code: 200, data: [] } as never);
});
afterEach(async () => { cleanup(); await act(async () => { Modal.destroyAll(); await new Promise(resolve => setTimeout(resolve, 350)); }); });
function show(scriptId = '1') { return render(<I18nextProvider i18n={i18n}><TaskComposer scriptId={scriptId} onClose={vi.fn()} onCreated={vi.fn()} /></I18nextProvider>); }
async function selectOption(label: string, option: string) {
  const input = screen.getByRole('combobox', { name: label });
  fireEvent.mouseDown(input);
  fireEvent.click(await screen.findByText(option, { selector: '.ant-select-item-option-content' }));
  if (input.getAttribute('aria-expanded') === 'true') fireEvent.keyDown(input, { key: 'Escape', keyCode: 27, which: 27 });
}
async function advanceToOptions() {
  await screen.findByText('Saved script · v2 · bash');
  fireEvent.click(screen.getByRole('button', { name: 'Next' }));
  await selectOption(en.task.targetHost, 'Host (1)');
  const next = screen.getByRole('button', { name: 'Next' }) as HTMLButtonElement;
  await waitFor(() => expect(next.disabled).toBe(false));
  fireEvent.click(next);
}
it('requires a selection in the active target mode and associates the hint with its selector', async () => {
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [{ id: 3, name: 'East' }] } as never);
  vi.mocked(getTagList).mockResolvedValue({ code: 200, data: [{ id: 4, name: 'Prod' }] } as never);
  show();
  await screen.findByText('Saved script · v2 · bash');
  fireEvent.click(screen.getByRole('button', { name: 'Next' }));
  for (const [mode, label, option] of [
    [null, en.task.targetHost, 'Host (1)'],
    [en.task.byCluster, en.task.targetCluster, 'East'],
    [en.task.byTag, en.task.targetTag, 'Prod'],
  ] as const) {
    if (mode) await selectOption(en.task.targetMode, mode);
    const next = screen.getByRole('button', { name: 'Next' }) as HTMLButtonElement;
    expect(next.disabled).toBe(true);
    fireEvent.click(next);
    expect(screen.getByRole('combobox', { name: label, description: en.task.composer.targetsRequired })).toBeTruthy();
    await selectOption(label, option);
    await waitFor(() => expect(next.disabled).toBe(false));
    expect(screen.queryByText(en.task.composer.targetsRequired)).toBeNull();
  }
  fireEvent.click(screen.getByRole('button', { name: 'Next' }));
  fireEvent.click(screen.getByRole('button', { name: 'Review' }));
  await screen.findByText(en.task.pleaseInputName);
  expect(document.activeElement).toBe(screen.getByLabelText(en.task.col.name));
  fireEvent.change(screen.getByLabelText(en.task.col.name), { target: { value: 'Tagged' } });
  fireEvent.click(screen.getByRole('button', { name: 'Review' }));
  await screen.findByText(en.task.composer.explicitExecute);
  expect(screen.getByRole('cell', { name: 'Prod' })).toBeTruthy();
  expect(createTask).not.toHaveBeenCalled();
});
it('blocks Next immediately after the last host is removed by keyboard', async () => {
  show();
  await advanceToOptions();
  fireEvent.click(screen.getByRole('button', { name: 'Back' }));
  const host = screen.getByRole('combobox', { name: en.task.targetHost });
  const next = screen.getByRole('button', { name: 'Next' }) as HTMLButtonElement;
  expect(next.disabled).toBe(false);
  fireEvent.keyDown(host, { key: 'Backspace', keyCode: 8, which: 8 });
  fireEvent.click(next);
  await screen.findByRole('combobox', { name: en.task.targetHost, description: en.task.composer.targetsRequired });
  expect(next.disabled).toBe(true);
});
it.each(['edit', 'back'])('ignores pending validation after %s', async action => {
  const original = Form.useForm;
  let resolve!: (value: object) => void;
  const delayed = new Promise<object>(done => { resolve = done; });
  let instance: ReturnType<typeof Form.useForm>[0] | undefined;
  vi.spyOn(Form, 'useForm').mockImplementation((...args) => {
    const result = original(...args);
    instance = result[0];
    return result;
  });
  try {
    show();
    await advanceToOptions();
    const validate = vi.spyOn(instance!, 'validateFields').mockReturnValueOnce(delayed as never);
    fireEvent.click(screen.getByRole('button', { name: 'Review' }));
    expect(validate).toHaveBeenCalledOnce();
    validate.mockRestore();
    if (action === 'back') fireEvent.click(screen.getByRole('button', { name: 'Back' }));
    else fireEvent.change(screen.getByLabelText(en.task.col.name), { target: { value: 'Changed while validating' } });
    await act(async () => resolve({ name: 'Old name', timeoutSeconds: 600, scriptId: 1, agentIds: ['h'] }));
    expect(screen.queryByText(en.task.composer.explicitExecute)).toBeNull();
    if (action === 'back') expect(screen.getByRole('combobox', { name: en.task.targetHost })).toBeTruthy();
    expect(createTask).not.toHaveBeenCalled();
  } finally { vi.mocked(Form.useForm).mockRestore(); }
});
it('loads authoritative script and schema without executing on navigation', async () => {
  show(); await screen.findByText('Saved script · v2 · bash');
  expect(getScript).toHaveBeenCalledWith(1);
  expect(getScriptParameters).toHaveBeenCalledWith(1);
  expect(createTask).not.toHaveBeenCalled();
});
it('requires explicit execute and sends a frozen reviewed request through risk confirmation', async () => {
  vi.mocked(createTask).mockResolvedValue({ code: 449, data: { overallRisk: 'HIGH', explanation: 'Review risk' } } as never);
  vi.mocked(submitTaskForApproval).mockResolvedValue({ code: 200 } as never);
  show();
  await advanceToOptions();
  fireEvent.change(screen.getByLabelText(en.task.col.name), { target: { value: 'Frozen request' } });
  fireEvent.change(screen.getByLabelText('value'), { target: { value: 'secret-parameter' } });
  fireEvent.click(screen.getByRole('button', { name: 'Review' }));
  await screen.findByText(en.task.composer.explicitExecute);
  expect(createTask).not.toHaveBeenCalled();
  expect(screen.getByRole('definition').textContent).toBe('••••••');
  expect(screen.queryByText('secret-parameter')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: en.task.composer.showValues }));
  expect(screen.getByRole('definition').textContent).toBe('secret-parameter');
  fireEvent.click(screen.getByRole('button', { name: en.task.composer.back }));
  fireEvent.click(screen.getByRole('button', { name: en.task.composer.review }));
  await screen.findByText(en.task.composer.explicitExecute);
  expect(screen.getByRole('definition').textContent).toBe('••••••');
  fireEvent.click(screen.getByRole('button', { name: en.task.executeTask }));
  fireEvent.click(await screen.findByRole('button', { name: en.task.risk.submitApproval }));
  await waitFor(() => expect(submitTaskForApproval).toHaveBeenCalledOnce());
  expect(submitTaskForApproval).toHaveBeenCalledWith(vi.mocked(createTask).mock.calls[0][0]);
  expect(createTask).toHaveBeenCalledWith(expect.objectContaining({ agentIds: ['h'], parameters: { value: 'secret-parameter' } }));
});
it.each([{ keys: [] }, { keys: ['value'] }])('omits reveal when there are no values for $keys', async ({ keys }) => {
  vi.mocked(getScriptParameters).mockResolvedValue({ code: 200, data: keys } as never);
  show();
  await advanceToOptions();
  fireEvent.change(screen.getByLabelText(en.task.col.name), { target: { value: 'No values' } });
  fireEvent.click(screen.getByRole('button', { name: 'Review' }));
  await screen.findByText(en.task.composer.explicitExecute);
  expect(screen.queryByRole('button', { name: en.task.composer.showValues })).toBeNull();
  expect(screen.queryByText('••••••')).toBeNull();
  if (keys.length) expect(screen.getByRole('definition').textContent).toBe('—');
  else expect(screen.getAllByText(en.task.composer.noParameters).some(node => !isInaccessible(node))).toBe(true);
});
it('keeps banned requests non-confirmable', async () => {
  vi.mocked(createTask).mockResolvedValue({ code: 449, data: { overallRisk: 'BANNED' } } as never);
  show();
  await advanceToOptions();
  fireEvent.change(screen.getByLabelText(en.task.col.name), { target: { value: 'Banned request' } });
  fireEvent.click(screen.getByRole('button', { name: 'Review' }));
  await screen.findByText(en.task.composer.explicitExecute);
  fireEvent.click(screen.getByRole('button', { name: en.task.executeTask }));
  await screen.findByText(en.task.risk.notConfirmable);
  expect(submitTaskForApproval).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: en.task.composer.back }));
  expect(screen.queryByText(en.task.risk.notConfirmable)).toBeNull();
  expect(screen.getByDisplayValue('Banned request')).toBeTruthy();
});
it('destroys and invalidates an orphan risk confirmation before its follow-up POST', async () => {
  const original = Modal.confirm;
  let confirm!: () => unknown;
  const spy = vi.spyOn(Modal, 'confirm').mockImplementation(options => {
    confirm = options.onOk as () => unknown;
    return original(options);
  });
  vi.mocked(createTask).mockResolvedValue({ code: 449, data: { overallRisk: 'HIGH', explanation: 'Risk' } } as never);
  const view = show();
  await advanceToOptions();
  fireEvent.change(screen.getByLabelText(en.task.col.name), { target: { value: 'Leaving' } });
  fireEvent.click(screen.getByRole('button', { name: 'Review' }));
  await screen.findByText(en.task.composer.explicitExecute);
  fireEvent.click(screen.getByRole('button', { name: en.task.executeTask }));
  await waitFor(() => expect(confirm).toBeTypeOf('function'));
  view.unmount();
  await act(async () => { await confirm(); });
  expect(submitTaskForApproval).not.toHaveBeenCalled();
  spy.mockRestore();
});
it.each(['bad', '-1', '0', '9007199254740992'])('blocks malformed script handoff %s', async id => {
  show(id);
  await screen.findByText(en.task.composer.scriptFailed);
  expect(getScript).not.toHaveBeenCalled();
  expect((screen.getByRole('button', { name: 'Next' }) as HTMLButtonElement).disabled).toBe(true);
});
it('does not treat failed parameter loading as an empty successful schema', async () => {
  vi.mocked(getScriptParameters).mockRejectedValue(new Error('offline'));
  show(); await screen.findByText(en.task.composer.scriptFailed);
  expect((screen.getByRole('button', { name: 'Next' }) as HTMLButtonElement).disabled).toBe(true);
});
it('ignores stale script responses when source identity changes', async () => {
  let resolve!: (value: never) => void;
  vi.mocked(getScript).mockReturnValueOnce(new Promise(done => { resolve = done; })).mockResolvedValue({ code: 200, data: { ...script, id: 2, name: 'Second' } } as never);
  const view = show();
  await waitFor(() => expect(getScript).toHaveBeenCalledWith(1));
  view.rerender(<I18nextProvider i18n={i18n}><TaskComposer scriptId="2" onClose={vi.fn()} onCreated={vi.fn()} /></I18nextProvider>);
  await waitFor(() => expect(getScript).toHaveBeenCalledWith(2));
  await act(async () => resolve({ code: 200, data: script } as never));
  expect(await screen.findByText('Second · v2 · bash')).toBeTruthy();
  expect(screen.queryByText('Saved script · v2 · bash')).toBeNull();
  expect(getHostList).toHaveBeenCalledOnce();
});

it('does not open a risk dialog for a create response from a previous account', async () => {
  let resolve!: (value: never) => void;
  vi.mocked(createTask).mockReturnValueOnce(new Promise(done => { resolve = done; }));
  const created = vi.fn();
  render(<I18nextProvider i18n={i18n}><TaskComposer scriptId="1" onClose={vi.fn()} onCreated={created} /></I18nextProvider>);
  await advanceToOptions();
  fireEvent.change(screen.getByLabelText(en.task.col.name), { target: { value: 'Old draft' } });
  fireEvent.click(screen.getByRole('button', { name: 'Review' }));
  await screen.findByText(en.task.composer.explicitExecute);
  fireEvent.click(screen.getByRole('button', { name: en.task.executeTask }));
  expect(createTask).toHaveBeenCalledOnce();
  const confirm = vi.spyOn(Modal, 'confirm');
  try {
    await act(async () => {
      clearSession();
      resolve({ code: 449, data: { overallRisk: 'HIGH', explanation: 'Previous account' } } as never);
    });
    expect(confirm).not.toHaveBeenCalled();
    expect(created).not.toHaveBeenCalled();
    expect(submitTaskForApproval).not.toHaveBeenCalled();
    expect(screen.queryByText(en.task.composer.explicitExecute)).toBeNull();
  } finally { confirm.mockRestore(); }
});
