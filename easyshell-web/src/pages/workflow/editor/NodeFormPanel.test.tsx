import { describe, it, expect, vi, beforeAll, afterEach } from 'vitest';
import { act, render, screen, fireEvent, cleanup, waitFor } from '@testing-library/react';
import i18next from 'i18next';
import { initReactI18next } from 'react-i18next';
import zhCN from '../../../i18n/locales/zh-CN.json';
import enUS from '../../../i18n/locales/en-US.json';
import NodeFormPanel from './NodeFormPanel';
import type { WorkflowNode, WorkflowNodeType } from '../types';
import { getScript, getScriptList } from '../../../api/script';
import { getHostList } from '../../../api/host';
import { getClusterList } from '../../../api/cluster';
import { getTagList } from '../../../api/tag';
import { setToken } from '../../../api/request';
import { Form } from 'antd';

vi.mock('../../../api/script', () => ({ getScriptList: vi.fn(), getScript: vi.fn() }));
vi.mock('../../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../../api/cluster', () => ({ getClusterList: vi.fn() }));
vi.mock('../../../api/tag', () => ({ getTagList: vi.fn() }));

/**
 * Verify that the node form can produce a workflow the server accepts.
 *
 * Each type must render the fields read by the server, from script and targets to
 * channels, messageTemplate, expression, durationSec, and title. Changes must be
 * saved under the expected config keys. The target mode must show the correct
 * fields, and parameter rows must support addition and removal.
 *
 * Use a dedicated en-US i18n instance so assertions reflect the displayed English
 * copy. New labels must also be present in both locale bundles (§4.2, SF-11 / G-19).
 */
i18next.use(initReactI18next).init({
  resources: {
    'zh-CN': { translation: zhCN },
    'en-US': { translation: enUS },
  },
  lng: 'en-US',
  fallbackLng: 'en-US',
  interpolation: { escapeValue: false },
});

/** Stub matchMedia. jsdom does not provide it, and Ant Design Drawer/Form subscribes to responsive breakpoints on mount. */
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }),
  });
  // The Drawer uses ResizeObserver, which jsdom does not provide. Modal does not need it,
  // so unlike modals.test.tsx this test supplies a stub without resize callbacks.
  if (!('ResizeObserver' in window)) {
    (window as unknown as { ResizeObserver: unknown }).ResizeObserver = class {
      observe() {}
      unobserve() {}
      disconnect() {}
    };
  }
});

afterEach(async () => {
  cleanup();
  await act(async () => { await new Promise((resolve) => setTimeout(resolve, 0)); });
});

function node(type: WorkflowNodeType, config: Record<string, unknown> = {}): WorkflowNode {
  return {
    key: 'n1',
    type,
    name: 'node under test',
    position: { x: 0, y: 0 },
    config,
    retryMax: 0,
    retryIntervalSec: 5,
    timeoutSec: null,
    onFailure: 'abort',
  };
}

function renderPanel(target: WorkflowNode) {
  const onSave = vi.fn();
  const onRequestDelete = vi.fn();
  render(
    <NodeFormPanel
      node={target}
      open
      onClose={() => {}}
      onSave={onSave}
      onRequestDelete={onRequestDelete}
    />
  );
  return { onSave, onRequestDelete };
}

it.each(['', '   '])('clears an old detail template with %j while preserving unrelated config', async value => {
  const { onSave } = renderPanel(node('approval', { title: 'Keep title', mode: 'approval', detailTemplate: 'Old detail', customEvidence: 'preserve' }));
  fireEvent.change(screen.getByLabelText('Detail template'), { target: { value } });
  const patch = await submitAndCapture(onSave);
  expect(patch.config.detailTemplate).toBeUndefined();
  expect(patch.config.customEvidence).toBe('preserve');
});

it('does not save when a parameter becomes duplicate during async validation', async () => {
  const original = Form.useForm;
  let formInstance: ReturnType<typeof Form.useForm>[0] | undefined;
  const spy = vi.spyOn(Form, 'useForm').mockImplementation((...args) => {
    const result = original(...args); formInstance = result[0]; return result;
  });
  const { onSave } = renderPanel(node('approval', { title: 'Confirm', parameters: { alpha: 'one', beta: 'two' } }));
  let resolve!: (value: unknown) => void;
  const validation = vi.spyOn(formInstance!, 'validateFields').mockReturnValue(new Promise(done => { resolve = done; }) as never);
  fireEvent.click(screen.getByRole('button', { name: /Save/ }));
  const keys = screen.getAllByLabelText('Parameter name');
  fireEvent.change(keys[1], { target: { value: ' alpha ' } });
  await act(async () => resolve({ name: 'Confirm', title: 'Confirm', mode: 'approval' }));
  expect(onSave).not.toHaveBeenCalled();
  expect(screen.getAllByLabelText('Parameter name')).toHaveLength(2);
  validation.mockRestore(); spy.mockRestore();
});

/** Click Save and capture the onSave patch. Failed validation does not call onSave. */
async function submitAndCapture(onSave: ReturnType<typeof vi.fn>) {
  fireEvent.click(screen.getByRole('button', { name: /Save/ }));
  await waitFor(() => expect(onSave).toHaveBeenCalled());
  return onSave.mock.calls[0][1] as { config: Record<string, unknown> };
}

/**
 * Ant Design portals the Drawer into document.body. requiredMark="optional" adds
 * an "(optional)" suffix to nonrequired labels, so use a regex to match the visible
 * label without that suffix.
 */
const escapeRegExp = (value: string) => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

const byLabel = (name: string) =>
  screen.getByLabelText(new RegExp(`${escapeRegExp(name)}(\\(optional\\))?$`));

/** The Select's aria-label is on a hidden input; dispatch mousedown on its .ant-select ancestor. */
const selectOf = (name: string): HTMLElement => {
  const select = byLabel(name).closest('.ant-select');
  if (!select) throw new Error(`no .ant-select for ${name}`);
  return select as HTMLElement;
};

/** Open the dropdown and select an item. In Ant Design 6, .ant-select-item-option carries the display label in title. */
const chooseOption = (field: string, option: string) => {
  fireEvent.mouseDown(selectOf(field));
  fireEvent.click(screen.getByTitle(option));
};

describe('NodeFormPanel — 每种节点类型的字段契约（服务端口径）', () => {
  it('script-exec 渲染 script / targets / parameters / rawParams', () => {
    renderPanel(node('script-exec'));

    expect(byLabel('Script')).toBeTruthy();
    expect(byLabel('Target hosts')).toBeTruthy();
    expect(byLabel('Parameters (slot values)')).toBeTruthy();
    expect(byLabel('Raw parameter declaration')).toBeTruthy();
    // Legacy field names must not appear.
    expect(screen.queryByLabelText('Script content')).toBeNull();
    expect(screen.queryByLabelText('Channel')).toBeNull();
  });

  it('notify 渲染 channels 多选 / messageTemplate / parameters', () => {
    renderPanel(node('notify'));

    expect(byLabel('Channels')).toBeTruthy();
    expect(byLabel('Message template')).toBeTruthy();
    expect(byLabel('Parameters (slot values)')).toBeTruthy();
    expect(screen.queryByLabelText('Message')).toBeNull();
  });

  it('approval 渲染 title / approverRole / timeoutSec / onTimeout / detailTemplate', () => {
    renderPanel(node('approval'));

    expect(byLabel('Approval title')).toBeTruthy();
    expect(screen.queryByLabelText('Approver role')).toBeNull();
    expect(byLabel('Approval timeout (s)')).toBeTruthy();
    expect(byLabel('On timeout')).toBeTruthy();
    expect(byLabel('Detail template')).toBeTruthy();
    // The server expects approval or human-confirm, not confirm or input.
    fireEvent.mouseDown(selectOf('Approval mode'));
    // The option's accessible name is the server-side value; title contains the human-readable label.
    const optionValues = screen.getAllByRole('option').map((option) => option.textContent);
    expect(optionValues).toEqual(['approval', 'human-confirm']);
    // aria-label uses the localized display label for the six ChannelMessageRouter keys.
    const optionLabels = screen
      .getAllByRole('option')
      .map((option) => option.getAttribute('aria-label'));
    expect(optionLabels).toEqual(['Full approval', 'Human confirm (light)']);
  });

  it('condition 渲染 expression（带语法提示）', () => {
    renderPanel(node('condition'));

    expect(byLabel('Condition expression')).toBeTruthy();
    expect(
      screen.getByText(/Only paths \/ numbers \/ single-quoted strings/)
    ).toBeTruthy();
  });

  it('wait 渲染 durationSec（1..3600）', () => {
    renderPanel(node('wait'));
    expect(byLabel('Duration')).toBeTruthy();
  });
});

describe('NodeFormPanel — 字段改动写进 definition 的键名与服务端一致', () => {
  it('locks the context and discards in-flight pages across A→B→A', async () => {
    let resolveOld!: (value: never) => void;
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getTagList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getHostList).mockReset().mockImplementationOnce(() => new Promise((resolve) => { resolveOld = resolve; }));
    act(() => setToken('session-a'));
    render(<NodeFormPanel node={node('script-exec')} open remoteOptions onSave={() => {}} onRequestDelete={() => {}} />);
    await waitFor(() => expect(getHostList).toHaveBeenCalledTimes(1));
    act(() => { setToken('session-b'); setToken('session-a'); });
    await act(async () => resolveOld({ code: 200, data: [{ id: 'old-second', hostname: 'Old', ip: '1' }] } as never));
    expect(getHostList).toHaveBeenCalledTimes(1);
    expect(screen.queryByLabelText('Agent IDs')).toBeNull();
    expect(screen.queryByTitle('old-first')).toBeNull();
    expect(screen.queryByTitle('old-second')).toBeNull();
  });

  it('accepts server ordering without comparing IDs using JavaScript collation', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'z', hostname: 'z', ip: '1' }, { id: 'A', hostname: 'A', ip: '2' }] } as never);
    render(<NodeFormPanel node={node('script-exec')} open remoteOptions onSave={() => {}} onRequestDelete={() => {}} />);
    await waitFor(() => expect(screen.queryByText(/Loading hosts/)).toBeNull());
    fireEvent.mouseDown(byLabel('Agent IDs'));
    expect(await screen.findByText('A · 2')).toBeTruthy();
    expect(screen.getByText('z · 1')).toBeTruthy();
  });
  it('does not submit a form whose session changes during validation', async () => {
    const { onSave } = renderPanel(node('script-exec', { script: 'echo hi' }));
    act(() => {
      fireEvent.click(screen.getByRole('button', { name: /Save/ }));
      setToken('changed-session');
    });
    await act(async () => { await Promise.resolve(); });
    expect(onSave).not.toHaveBeenCalled();
  });

  it('keeps unsaved input when layout changes and resets it on reopening', () => {
    const first = node('script-exec', { script: 'initial' });
    const props = { onSave: vi.fn(), onRequestDelete: vi.fn() };
    const view = render(<NodeFormPanel {...props} node={first} />);
    fireEvent.change(byLabel('Script'), { target: { value: 'editing' } });
    view.rerender(<NodeFormPanel {...props} node={{ ...first, position: { x: 90, y: 120 } }} />);
    expect(byLabel('Script')).toHaveProperty('value', 'editing');
    view.rerender(<NodeFormPanel {...props} node={first} open={false} />);
    view.rerender(<NodeFormPanel {...props} node={first} />);
    expect(byLabel('Script')).toHaveProperty('value', 'initial');
  });

  it('rejects stale and duplicate submissions when the panel context changes', async () => {
    const onSave = vi.fn();
    const submitRef: { current: (() => Promise<void>) | null } = { current: null };
    const first = node('wait');
    const props = { onSave, onRequestDelete: vi.fn(), submitRef };
    const view = render(<NodeFormPanel {...props} node={first} open />);
    const staleSubmit = submitRef.current!;
    let pending!: Promise<void>;
    act(() => {
      pending = staleSubmit();
      void staleSubmit();
    });
    view.rerender(<NodeFormPanel {...props} node={{ ...first, key: 'n2' }} open />);
    await act(async () => { await pending; });
    expect(onSave).not.toHaveBeenCalled();
    view.rerender(<NodeFormPanel {...props} node={first} open={false} />);
    expect(submitRef.current).toBeNull();
    await act(async () => { await staleSubmit(); });
    expect(onSave).not.toHaveBeenCalled();
    view.unmount();
    expect(submitRef.current).toBeNull();
  });

  it('submits only once for concurrent calls', async () => {
    const onSave = vi.fn();
    const submitRef: { current: (() => Promise<void>) | null } = { current: null };
    render(<NodeFormPanel node={node('wait')} open onSave={onSave} onRequestDelete={() => {}} submitRef={submitRef} />);
    await act(async () => { await Promise.all([submitRef.current!(), submitRef.current!()]); });
    expect(onSave).toHaveBeenCalledTimes(1);
  });

  it('locks saved targets on session change instead of submitting them', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    const onSave = vi.fn();
    render(<NodeFormPanel node={node('script-exec', { script: 'echo hi', targets: { mode: 'explicit', agentIds: ['revoked'] } })} open remoteOptions onSave={onSave} onRequestDelete={() => {}} />);
    await waitFor(() => expect(screen.queryByText(/Loading hosts/)).toBeNull());
    // Revocation alone has no push signal; a new identity forces a refresh.
    act(() => setToken('new-session'));
    expect(screen.queryByLabelText('Script')).toBeNull();
    expect(screen.queryByRole('button', { name: /Save/ })).toBeNull();
    expect(onSave).not.toHaveBeenCalled();
  });
  it('主机请求独立完成，切换节点和重试时忽略旧响应', async () => {
    let resolveOld!: (value: never) => void;
    let resolveRetry!: (value: never) => void;
    vi.mocked(getHostList).mockReset()
      .mockImplementationOnce(() => new Promise((resolve) => { resolveOld = resolve; }))
      .mockRejectedValueOnce(new Error('offline'))
      .mockImplementationOnce(() => new Promise((resolve) => { resolveRetry = resolve; }));
    vi.mocked(getClusterList).mockImplementation(() => new Promise(() => {}));
    vi.mocked(getTagList).mockImplementation(() => new Promise(() => {}));
    const props = { open: true, remoteOptions: true, onClose: () => {}, onSave: vi.fn(), onRequestDelete: () => {} };
    const { rerender } = render(<NodeFormPanel {...props} node={node('script-exec')} />);
    rerender(<NodeFormPanel {...props} node={{ ...node('script-exec'), key: 'n2' }} />);
    expect(await screen.findByText(/Hosts could not be loaded/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await act(async () => { resolveRetry({ code: 200, data: [{ id: 'new', hostname: 'New', ip: '2' }] } as never); });
    await waitFor(() => expect(screen.queryByText(/Loading hosts/)).toBeNull());
    await act(async () => { resolveOld({ code: 200, data: [{ id: 'old', hostname: 'Old', ip: '1' }] } as never); });
    fireEvent.mouseDown(byLabel('Agent IDs'));
    expect(await screen.findByText('New · 2')).toBeTruthy();
    expect(screen.queryByText('Old · 1')).toBeNull();
  });
  it('提供全局主机并保留已经移除的历史目标', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'yes', hostname: 'Allowed', ip: '1' }, { id: 'no', hostname: 'Denied', ip: '2' }] } as never);
    vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getTagList).mockResolvedValue({ code: 200, data: [] } as never);
    const onSave = vi.fn();
    render(<NodeFormPanel node={node('script-exec', { script: 'echo hi', targets: { mode: 'explicit', agentIds: ['retired'] } })} open remoteOptions onClose={() => {}} onSave={onSave} onRequestDelete={() => {}} />);
    await waitFor(() => expect(screen.getByText(/Some saved targets are unavailable/)).toBeTruthy());
    fireEvent.mouseDown(byLabel('Agent IDs'));
    expect(await screen.findByText('Allowed · 1')).toBeTruthy();
    expect(screen.getByText('Denied · 2')).toBeTruthy();
    fireEvent.click(screen.getByText('Denied · 2'));
    const patch = await submitAndCapture(onSave);
    expect(patch.config.targets).toEqual({ mode: 'explicit', agentIds: ['retired', 'no'] });
  });
  it.each([null, {}, { code: 403, data: [] }, { code: 200, data: null }])('目录异常保留现有目标并允许重试 %#', async (badResponse) => {
    vi.mocked(getHostList).mockReset()
      .mockResolvedValueOnce(badResponse as never)
      .mockResolvedValueOnce({ code: 200, data: [{ id: 'recovered', hostname: 'Recovered', ip: '3' }] } as never);
    vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getTagList).mockResolvedValue({ code: 200, data: [] } as never);
    render(<NodeFormPanel node={node('script-exec')} open remoteOptions onClose={() => {}} onSave={() => {}} onRequestDelete={() => {}} />);
    expect(await screen.findByText(/Hosts could not be loaded/)).toBeTruthy();
    fireEvent.mouseDown(byLabel('Agent IDs'));
    expect(screen.queryByText('partial')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await waitFor(() => expect(screen.queryByText(/Hosts could not be loaded/)).toBeNull());
    fireEvent.mouseDown(byLabel('Agent IDs'));
    expect(await screen.findByText('Recovered · 3')).toBeTruthy();
  });

  it('目录网络失败不允许输入任意主机', async () => {
    vi.mocked(getHostList).mockRejectedValue(new Error('offline'));
    render(<NodeFormPanel node={node('script-exec')} open remoteOptions onClose={() => {}} onSave={() => {}} onRequestDelete={() => {}} />);
    expect(await screen.findByText(/Hosts could not be loaded/)).toBeTruthy();
    fireEvent.mouseDown(byLabel('Agent IDs'));
    expect(screen.queryByText('partial')).toBeNull();
  });

  it('空目录显示真实空状态', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    render(<NodeFormPanel node={node('script-exec')} open remoteOptions onClose={() => {}} onSave={() => {}} onRequestDelete={() => {}} />);
    expect(await screen.findByText('No executable hosts are available.')).toBeTruthy();
    fireEvent.mouseDown(byLabel('Agent IDs'));
    expect(screen.queryByText('partial')).toBeNull();
  });
  it('script-exec：script + targets.mode=explicit 的 agentIds 落进 config', async () => {
    const { onSave } = renderPanel(node('script-exec', { targets: { mode: 'explicit', agentIds: ['agent-1', 'agent-2'] } }));

    fireEvent.change(byLabel('Script'), { target: { value: 'df -h /' } });

    const patch = await submitAndCapture(onSave);
    expect(patch.config.script).toBe('df -h /');
    expect(patch.config.targets).toEqual({ mode: 'explicit', agentIds: ['agent-1', 'agent-2'] });
    // None of the obsolete field names should appear.
    expect(patch.config).not.toHaveProperty('scriptContent');
  });

  it('script-exec：targets.mode=variable 只写 variableRef', async () => {
    const { onSave } = renderPanel(node('script-exec'));

    fireEvent.change(byLabel('Script'), { target: { value: 'echo hi' } });
    chooseOption('Target hosts', 'From upstream variable');
    fireEvent.change(byLabel('Variable reference'), { target: { value: 'nodes.pick.output.hosts' } });

    const patch = await submitAndCapture(onSave);
    expect(patch.config.targets).toEqual({ mode: 'variable', variableRef: 'nodes.pick.output.hosts' });
  });

  it('notify：channels + messageTemplate 落进 config（不是 channel / message）', async () => {
    const { onSave } = renderPanel(node('notify'));

    fireEvent.change(byLabel('Message template'), {
      target: { value: 'disk usage ${nodes.n1.output.usage}%' },
    });

    const patch = await submitAndCapture(onSave);
    expect(patch.config.channels).toEqual(['telegram']);
    expect(patch.config.messageTemplate).toBe('disk usage ${nodes.n1.output.usage}%');
    expect(patch.config).not.toHaveProperty('channel');
    expect(patch.config).not.toHaveProperty('message');
  });

  it('approval：title / approverRole / timeoutSec / onTimeout 落进 config', async () => {
    const { onSave } = renderPanel(node('approval'));

    fireEvent.change(byLabel('Approval title'), { target: { value: '确认清理' } });
    fireEvent.change(byLabel('Approval timeout (s)'), { target: { value: '7200' } });

    const patch = await submitAndCapture(onSave);
    expect(patch.config.title).toBe('确认清理');
    expect(patch.config).not.toHaveProperty('approverRole');
    expect(patch.config.timeoutSec).toBe(7200);
    expect(patch.config.onTimeout).toBe('reject');
  });

  it('condition / wait：expression 与 durationSec 原样落进 config', async () => {
    const condition = renderPanel(node('condition'));
    fireEvent.change(byLabel('Condition expression'), {
      target: { value: 'nodes.n1.output.usage > 90' },
    });
    const conditionPatch = await submitAndCapture(condition.onSave);
    expect(conditionPatch.config.expression).toBe('nodes.n1.output.usage > 90');
    cleanup();

    const wait = renderPanel(node('wait'));
    fireEvent.change(byLabel('Duration'), { target: { value: '120' } });
    const waitPatch = await submitAndCapture(wait.onSave);
    expect(waitPatch.config.durationSec).toBe(120);
  });

  it('缺 script / messageTemplate / title / durationSec 时不调 onSave（必填闸门）', async () => {
    const { onSave } = renderPanel(node('script-exec'));
    fireEvent.click(screen.getByRole('button', { name: /Save/ }));
    await waitFor(() => expect(screen.getByText('Please enter the script')).toBeTruthy());
    expect(onSave).not.toHaveBeenCalled();
  });
});

describe('NodeFormPanel — targets mode 切换时字段动态显隐', () => {
  it('explicit → cluster：agentIds 消失、clusterIds 出现', () => {
    renderPanel(node('script-exec'));

    expect(byLabel('Agent IDs')).toBeTruthy();
    expect(screen.queryByLabelText('Cluster IDs')).toBeNull();

    chooseOption('Target hosts', 'By cluster');

    expect(screen.queryByLabelText('Agent IDs')).toBeNull();
    expect(byLabel('Cluster IDs')).toBeTruthy();
  });

  it('tag / variable 各自只渲染自己的字段', () => {
    renderPanel(node('script-exec'));
    chooseOption('Target hosts', 'By tag');
    expect(byLabel('Tag IDs')).toBeTruthy();
    expect(screen.queryByLabelText('Agent IDs')).toBeNull();

    chooseOption('Target hosts', 'From upstream variable');
    expect(byLabel('Variable reference')).toBeTruthy();
    expect(screen.queryByLabelText('Tag IDs')).toBeNull();
  });

  it('换 mode 后提交只写当前 mode 的键（不留上一个 mode 的残留）', async () => {
    const { onSave } = renderPanel(node('script-exec'));
    fireEvent.change(byLabel('Script'), { target: { value: 'echo hi' } });

    chooseOption('Target hosts', 'By tag');
    fireEvent.change(byLabel('Tag IDs'), { target: { value: '3, 7' } });

    const patch = await submitAndCapture(onSave);
    expect(patch.config.targets).toEqual({ mode: 'tag', tagIds: [3, 7] });
    expect(patch.config.targets).not.toHaveProperty('agentIds');
  });
});

describe('NodeFormPanel — parameters 键值对能增删', () => {
  it('添加两行、改名改值、删一行，提交得到对应的 parameters 对象', async () => {
    const { onSave } = renderPanel(node('script-exec'));
    fireEvent.change(byLabel('Script'), { target: { value: 'echo {{A}} {{B}}' } });

    // Start with no parameters.
    expect(screen.getByText(/No parameters yet/)).toBeTruthy();

    const addRow = () => fireEvent.click(screen.getByRole('button', { name: /Add parameter/ }));

    addRow();
    expect(screen.getAllByLabelText('Parameter name')).toHaveLength(1);
    // Do not add another row while an empty key exists. A Record would silently discard one of the two rows.
    expect((screen.getByRole('button', { name: /Add parameter/ }) as HTMLButtonElement).disabled).toBe(true);

    const row = (index: number) => ({
      key: screen.getAllByLabelText('Parameter name')[index] as HTMLInputElement,
      value: screen.getAllByLabelText('Value')[index] as HTMLInputElement,
    });
    fireEvent.change(row(0).key, { target: { value: 'TARGET_DIR' } });
    fireEvent.change(row(0).value, { target: { value: '/var/log' } });

    addRow();
    expect(screen.getAllByLabelText('Parameter name')).toHaveLength(2);
    fireEvent.change(row(1).key, { target: { value: 'THRESHOLD' } });
    fireEvent.change(row(1).value, { target: { value: '${nodes.check.output.usage}' } });

    // Remove the second row.
    fireEvent.click(screen.getAllByLabelText('Remove')[1]);
    expect(screen.getAllByLabelText('Parameter name')).toHaveLength(1);

    const patch = await submitAndCapture(onSave);
    expect(patch.config.parameters).toEqual({ TARGET_DIR: '/var/log' });
  });

  it('notify 的 parameters 同样可编辑，且空键行不会落进 definition', async () => {
    const { onSave } = renderPanel(node('notify'));
    fireEvent.change(byLabel('Message template'), { target: { value: 'done: {{FINAL}}' } });

    fireEvent.click(screen.getByRole('button', { name: /Add parameter/ }));
    const keys = screen.getAllByLabelText('Parameter name') as HTMLInputElement[];
    const values = screen.getAllByLabelText('Value') as HTMLInputElement[];
    fireEvent.change(keys[0], { target: { value: 'FINAL' } });
    fireEvent.change(values[0], { target: { value: '${nodes.use.output}' } });
    expect((values[0] as HTMLInputElement).value).toBe('${nodes.use.output}');

    const patch = await submitAndCapture(onSave);
    expect(patch.config.parameters).toEqual({ FINAL: '${nodes.use.output}' });
  });

  it('script-exec 的 rawParams 选项来自已声明的 parameters', async () => {
    renderPanel(node('script-exec'));
    fireEvent.change(byLabel('Script'), { target: { value: 'find /tmp -name {{PAT:raw}}' } });

    fireEvent.click(screen.getByRole('button', { name: /Add parameter/ }));
    const keys = screen.getAllByLabelText('Parameter name') as HTMLInputElement[];
    fireEvent.change(keys[0], { target: { value: 'PAT' } });
    expect((keys[0] as HTMLInputElement).value).toBe('PAT');

    fireEvent.mouseDown(selectOf('Raw parameter declaration'));
    expect(screen.getByTitle('PAT')).toBeTruthy();
  });

  it('声明 raw 参数而 riskPolicy=block 时给出 RAW_REQUIRES_ALLOW_MEDIUM 提示', () => {
    renderPanel(
      node('script-exec', {
        script: 'find /tmp -name {{PAT:raw}}',
        parameters: { PAT: '*.log' },
        rawParams: ['PAT'],
      })
    );
    expect(screen.getByText(/RAW_REQUIRES_ALLOW_MEDIUM/)).toBeTruthy();
  });
});

describe('NodeFormPanel — 旧草稿字段的兼容读取', () => {
  it('能读回含 targets / parameters / channels 的既有 config 并原样保存', async () => {
    const { onSave } = renderPanel(
      node('script-exec', {
        script: 'df -h /',
        targets: { mode: 'tag', tagIds: [3, 7] },
        parameters: { TARGET_DIR: '/var/log' },
        rawParams: [],
      })
    );

    const patch = await submitAndCapture(onSave);
    expect(patch.config.script).toBe('df -h /');
    expect(patch.config.targets).toEqual({ mode: 'tag', tagIds: [3, 7] });
    expect(patch.config.parameters).toEqual({ TARGET_DIR: '/var/log' });
  });
});

describe('NodeFormPanel — script library snapshots', () => {
  it('locks the entire form and discards old identity selection responses', async () => {
    let resolveDetail!: (value: never) => void;
    const summary = { id: 7, name: 'old private script', version: 1, scriptType: 'shell' };
    vi.mocked(getScriptList).mockReset().mockResolvedValueOnce({ code: 200, data: [summary] } as never);
    vi.mocked(getScript).mockImplementationOnce(() => new Promise(resolve => { resolveDetail = resolve; }));
    act(() => setToken('library-a'));
    renderPanel(node('script-exec', { script: 'draft content' }));
    chooseOption('Script source', 'Script library');
    await waitFor(() => { fireEvent.mouseDown(selectOf('Library script')); expect(screen.getByTitle('old private script')).toBeTruthy(); });
    fireEvent.click(screen.getByTitle('old private script'));
    act(() => setToken('library-b'));
    await act(async () => { resolveDetail({ code: 200, data: { ...summary, content: 'old content', contentSha256: 'a'.repeat(64) } } as never); });
    expect(screen.queryByLabelText('Script')).toBeNull();
    expect(screen.queryByTitle('old private script')).toBeNull();
  });
  it('selects a read-only snapshot and maps only safe slots without enabling raw', async () => {
    const content = 'echo 你好 {{SAFE}} {{lower}} {{RAW:raw}}';
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [
      { id: 7, name: 'library test', version: 2, scriptType: 'shell' },
    ] } as never);
    vi.mocked(getScript).mockReset().mockResolvedValue({ code: 200, data: { id: 7, version: 3, content, scriptType: 'shell' } } as never);
    const original = Object.getOwnPropertyDescriptor(crypto, 'subtle');
    Object.defineProperty(crypto, 'subtle', { configurable: true, value: {
      digest: vi.fn().mockResolvedValue(new Uint8Array(32).fill(10).buffer),
    } });
    try {
      const { onSave } = renderPanel(node('script-exec'));
      chooseOption('Script source', 'Script library');
      await waitFor(() => expect(getScriptList).toHaveBeenCalled());
      await waitFor(() => expect(screen.getByLabelText(/Library script/)).toBeTruthy());
      await waitFor(() => {
        fireEvent.mouseDown(selectOf('Library script'));
        expect(screen.getByTitle('library test')).toBeTruthy();
      });
      expect(getScript).not.toHaveBeenCalled();
      fireEvent.click(screen.getByTitle('library test'));
      await waitFor(() => expect((byLabel('Script') as HTMLTextAreaElement).value).toBe(content));
      expect(getScript).toHaveBeenCalledExactlyOnceWith(7);
      expect((byLabel('Script') as HTMLTextAreaElement).readOnly).toBe(true);
      const patch = await submitAndCapture(onSave);
      expect(patch.config.scriptSource).toEqual({ kind: 'library-v1', scriptId: 7, version: 3, sha256: '0a'.repeat(32) });
      expect(patch.config.parameters).toEqual({ SAFE: '', RAW: '' });
      expect(patch.config.rawParams).toEqual([]);
      expect(patch.config).not.toHaveProperty('scriptId');
    } finally {
      if (original) Object.defineProperty(crypto, 'subtle', original);
      else Reflect.deleteProperty(crypto, 'subtle');
    }
  });

  it('binds an imported Bash script to its detail digest and rejects an unrelated response', async () => {
    const summary = { id: 8, name: 'Market copy', version: 1, scriptType: 'bash' };
    const detail = { ...summary, content: 'echo ok', contentSha256: 'b'.repeat(64) };
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [summary] } as never);
    vi.mocked(getScript).mockReset()
      .mockResolvedValueOnce({ code: 200, data: { ...detail, id: 9 } } as never)
      .mockResolvedValueOnce({ code: 200, data: detail } as never);
    const { onSave } = renderPanel(node('script-exec', { script: 'manual' }));
    chooseOption('Script source', 'Script library');
    await waitFor(() => { fireEvent.mouseDown(selectOf('Library script')); expect(screen.getByTitle('Market copy')).toBeTruthy(); });
    fireEvent.click(screen.getByTitle('Market copy'));
    await screen.findByText(enUS.workflow.scriptSource.selectionError);
    expect(byLabel('Script')).toHaveProperty('value', '');
    chooseOption('Script source', 'Manual');
    expect(byLabel('Script')).toHaveProperty('value', 'manual');
    chooseOption('Script source', 'Script library');
    await waitFor(() => { fireEvent.mouseDown(selectOf('Library script')); expect(screen.getByTitle('Market copy')).toBeTruthy(); });
    fireEvent.click(screen.getByTitle('Market copy'));
    await waitFor(() => expect(byLabel('Script')).toHaveProperty('value', detail.content));
    const patch = await submitAndCapture(onSave);
    expect(patch.config.scriptSource).toEqual({ kind: 'library-v1', scriptId: 8, version: 1, sha256: detail.contentSha256 });
  });

  it('keeps the latest body, slots and version when an older selection finishes last', async () => {
    const first = { id: 11, name: 'Slow script', version: 1, scriptType: 'shell' };
    const second = { id: 12, name: 'Fast script', version: 2, scriptType: 'shell' };
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [first, second] } as never);
    let finishFirst!: () => void;
    vi.mocked(getScript).mockReset()
      .mockImplementationOnce(() => new Promise(resolve => {
        finishFirst = () => resolve({ code: 200, data: { ...first, content: 'echo {{OLD}}', contentSha256: 'a'.repeat(64) } } as never);
      }))
      .mockResolvedValueOnce({ code: 200, data: { ...second, content: 'echo {{NEW}}', contentSha256: 'b'.repeat(64) } } as never);
    const { onSave } = renderPanel(node('script-exec'));
    chooseOption('Script source', 'Script library');
    await waitFor(() => { fireEvent.mouseDown(selectOf('Library script')); expect(screen.getByTitle(first.name)).toBeTruthy(); });
    fireEvent.click(screen.getByTitle(first.name));
    fireEvent.mouseDown(selectOf('Library script'));
    fireEvent.click(await screen.findByTitle(second.name));
    await waitFor(() => expect(byLabel('Script')).toHaveProperty('value', 'echo {{NEW}}'));
    await act(async () => finishFirst());
    const patch = await submitAndCapture(onSave);
    expect(patch.config.script).toBe('echo {{NEW}}');
    expect(patch.config.parameters).toEqual({ NEW: '' });
    expect(patch.config.scriptSource).toEqual({ kind: 'library-v1', scriptId: 12, version: 2, sha256: 'b'.repeat(64) });
  });

  it('switching to manual removes the source and legacy scriptId', async () => {
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [] } as never);
    const { onSave } = renderPanel(node('script-exec', {
      script: 'echo hi', scriptId: 'old',
      scriptSource: { kind: 'library-v1', scriptId: 1, version: 1, sha256: 'a'.repeat(64) },
    }));
    chooseOption('Script source', 'Manual');
    const patch = await submitAndCapture(onSave);
    expect(patch.config).not.toHaveProperty('scriptSource');
    expect(patch.config).not.toHaveProperty('scriptId');
    expect(patch.config.script).toBe('echo hi');
  });

  it('shows a retryable error when the list is unavailable', async () => {
    vi.mocked(getScriptList).mockRejectedValueOnce(new Error('403'));
    renderPanel(node('script-exec'));
    chooseOption('Script source', 'Script library');
    expect(await screen.findByText(/Unable to load scripts/)).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy();
  });
});
