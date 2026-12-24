import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider, Modal, message } from 'antd';
import { BrowserRouter } from 'react-router-dom';
import { clearSession, getSessionEpoch } from '../../api/request';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
import SchedulePage from './scheduled';
import {
  createScheduledTask,
  deleteScheduledTask,
  disableScheduledTask,
  enableScheduledTask,
  getAiConfig,
  getInspectReport,
  getScheduledOccurrences,
  getScheduledTask,
  getScheduledTasks,
  getTemplates,
  updateScheduledTask,
} from '../../api/ai';
import { getHostList } from '../../api/host';
import { getClusterList } from '../../api/cluster';
import { getTagList } from '../../api/tag';
import { getScript, getScriptList } from '../../api/script';
import { getUserDirectory, getUserList } from '../../api/system';
import type { AiScheduledTask, ApiResponse } from '../../types';

vi.mock('../../api/ai', () => ({
  getScheduledTasks: vi.fn(),
  createScheduledTask: vi.fn(),
  updateScheduledTask: vi.fn(),
  deleteScheduledTask: vi.fn(),
  enableScheduledTask: vi.fn(),
  disableScheduledTask: vi.fn(),
  runScheduledTask: vi.fn(),
  getTemplates: vi.fn(),
  getAiConfig: vi.fn(),
  getScheduledOccurrences: vi.fn(),
  getInspectReport: vi.fn(),
  getScheduledTask: vi.fn(),
}));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({
  status: 'ready', groups: [{ provider: 'provider-a', models: [{ provider: 'provider-a', model: 'm1', label: 'Review model' }] }],
}) }));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn() }));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn() }));
vi.mock('../../api/script', () => ({ getScriptList: vi.fn(), getScript: vi.fn() }));
vi.mock('../../api/system', () => ({ getUserDirectory: vi.fn(), getUserList: vi.fn() }));
const locale = vi.hoisted(() => ({ prefix: '' }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => locale.prefix + key, i18n: { language: 'zh-CN', resolvedLanguage: 'zh-CN' } }) }));
vi.mock('@uiw/react-codemirror', () => ({ default: ({ value, onChange }: { value: string; onChange: (value: string) => void }) =>
  <textarea aria-label="Manual script" value={value} onChange={event => onChange(event.target.value)} /> }));
vi.mock('react-js-cron', async original => {
  const { converter } = await original<typeof import('react-js-cron')>();
  const { useEffect } = await import('react');
  return { converter, Cron: ({ value, setValue }: { value: string; setValue: (value: string) => void }) => {
    useEffect(() => { setValue(value); }, [value, setValue]);
    return null;
  } };
});

function AiScheduled({ userId = 7, ...props }: React.ComponentProps<typeof SchedulePage> & { userId?: number }) {
  return <VerifiedSessionContext.Provider value={{ userId, epoch: getSessionEpoch() }}>
    <ConfigProvider theme={{ token: { motion: false } }}><BrowserRouter><SchedulePage {...props} /></BrowserRouter></ConfigProvider>
  </VerifiedSessionContext.Provider>;
}

function delayed<T>() {
  let finish!: (data: T) => void;
  const response = new Promise<ApiResponse<T>>(resolve => {
    finish = data => resolve({ code: 200, message: '', data });
  });
  return { response, finish };
}

const securityPolicyJson = JSON.stringify({
  objective: 'Check SSH exposure',
  scope: 'Linux hosts',
  provider: 'provider-a',
  model: 'm1',
  reasoningEffort: 'low',
  notifyPolicy: {
    minimumSeverity: 'MEDIUM',
    channels: ['inapp', 'feishu'],
    events: ['FINDING_NEW'],
    customField: 'keep-me',
  },
});

const securityTask = {
  definitionVersion: 6,
  executionUserId: 7,
  id: 5,
  name: 'Nightly security scan',
  description: 'Security scan',
  taskType: 'SECURITY_SCAN',
  cronExpression: '0 0 3 * * ?',
  timeZone: 'UTC',
  targetType: 'agent',
  targetIds: 'h1',
  scriptTemplate: null,
  aiPrompt: null,
  enabled: true,
  lastRunAt: null,
  nextRunAt: null,
  createdBy: 7,
  createdAt: '2026-11-20T00:00:00',
  updatedAt: '2026-11-20T00:00:00',
  notifyStrategy: null,
  notifyChannels: null,
  notifyAiPrompt: null,
  securityPolicyJson,
} as AiScheduledTask & { securityPolicyJson: string };

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({
      matches: false,
      addListener() {},
      removeListener() {},
      addEventListener() {},
      removeEventListener() {},
    }),
  });
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  };
});

beforeEach(() => {
  locale.prefix = '';
  window.history.pushState({}, '', '/');
  vi.mocked(getScheduledTasks).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getTemplates).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getAiConfig).mockResolvedValue({
    code: 200,
    data: { channels: { feishu: { enabled: true }, telegram: { enabled: false } } },
  } as never);
  vi.mocked(getHostList).mockResolvedValue({
    code: 200,
    data: [{ id: 'h1', hostname: 'web-1', ip: '10.0.0.1', status: 1 }],
  } as never);
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getTagList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getUserDirectory).mockResolvedValue({
    code: 200,
    message: '',
    data: [{ id: 7, username: 'scheduler-account', status: 1 }],
  } as never);
  vi.mocked(getScheduledTask).mockResolvedValue({ code: 200, data: securityTask } as never);
  vi.mocked(createScheduledTask).mockResolvedValue({ code: 200, data: securityTask } as never);
  vi.mocked(updateScheduledTask).mockResolvedValue({ code: 200, data: securityTask } as never);
});

afterEach(() => {
  cleanup();
  message.destroy();
  vi.restoreAllMocks();
  vi.resetAllMocks();
});

async function openCreate() {
  render(<AiScheduled />);
  await waitFor(() => expect(getUserDirectory).toHaveBeenCalled());
  await waitFor(() => expect(getHostList).toHaveBeenCalled());
  fireEvent.click(await screen.findByRole('button', { name: /scheduled\.createTask/ }));
  await screen.findByLabelText('scheduled.field.name');
}

async function fillCommonFields(name = 'Nightly security') {
  fireEvent.change(screen.getByLabelText('scheduled.field.name'), {
    target: { value: name },
  });
  fireEvent.mouseDown(screen.getByRole('combobox', { name: 'scheduled.field.targetIds' }));
  fireEvent.click(
    await screen.findByText('web-1 (10.0.0.1)', {
      selector: '.ant-select-item-option-content',
    }),
  );
}

async function chooseSecurityTaskType() {
  fireEvent.mouseDown(screen.getByRole('combobox', { name: 'scheduled.field.taskType' }));
  fireEvent.click(
    await screen.findByText('scheduled.taskType.securityScan', {
      selector: '.ant-select-item-option-content',
    }),
  );
  await screen.findByTestId('security-policy-section');
}

async function editOriginalScript(scriptTemplate: string | null = null) {
  const legacy = { ...securityTask, name: 'Inspect disks', taskType: 'disk', securityPolicyJson: undefined, enabled: false, scriptTemplate };
  vi.mocked(getScheduledTasks).mockResolvedValue({ code: 200, message: '', data: [legacy] });
  render(<AiScheduled />);
  fireEvent.click(await screen.findByRole('button', { name: /common\.actions/ }));
  fireEvent.click(await screen.findByRole('menuitem', { name: /common\.edit/ }));
  if (scriptTemplate == null) await screen.findByText('scheduled.previewBuiltIn');
}

async function chooseScript(label: string) {
  fireEvent.mouseDown(await screen.findByRole('combobox', { name: 'task.selectScript' }));
  fireEvent.click(await screen.findByText(label, { selector: '.ant-select-item-option-content' }));
}

async function enterScript(content: string) {
  fireEvent.click(screen.getByText('task.manualInput'));
  fireEvent.change(await screen.findByLabelText('Manual script'), { target: { value: content } });
}

describe('scheduled script options', () => {
  it('closes a pristine schedule immediately and guards a retained manual draft on reopen', async () => {
    const confirm = vi.spyOn(Modal, 'confirm').mockImplementation(() => ({ destroy: vi.fn(), update: vi.fn() }));
    await openCreate();
    fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(confirm).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: /scheduled\.createTask/ }));
    await enterScript('printf original');
    fireEvent.click(screen.getByText('nav.script_library'));
    fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
    expect(confirm).toHaveBeenCalledOnce();
    act(() => { confirm.mock.calls[0][0].onOk?.(); });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(createScheduledTask).not.toHaveBeenCalled();
  });

  it('protects an objective applied from a template without marking the loaded policy as changed', async () => {
    const confirm = vi.spyOn(Modal, 'confirm').mockImplementation(() => ({ destroy: vi.fn(), update: vi.fn() }));
    window.history.pushState({}, '', '/?taskType=SECURITY_SCAN&edit=5');
    render(<AiScheduled />);
    const objective = await screen.findByLabelText<HTMLTextAreaElement>('security.policy.objective');
    fireEvent.click(screen.getByText('security.schedUx.templates.ssh.label'));
    expect(objective.value).toContain('security.schedUx.templates.ssh.prompt');
    fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
    expect(confirm).toHaveBeenCalledOnce();
    act(() => { confirm.mock.calls[0][0].onCancel?.(); });
    expect(objective.value).toContain('security.schedUx.templates.ssh.prompt');
    fireEvent.change(objective, { target: { value: 'Check SSH exposure' } });
    fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
    expect(confirm).toHaveBeenCalledOnce();
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('keeps an existing dynamic script and paused state unless explicitly replaced', async () => {
    vi.mocked(getTemplates).mockRejectedValueOnce(new Error('offline')).mockResolvedValue({
      code: 200, data: [{ type: 'inspect', script: 'uptime' }, { type: 'disk', script: 'df -h' }],
    } as never);
    await editOriginalScript();
    fireEvent.click(screen.getByText('scheduled.previewBuiltIn'));
    fireEvent.click(await screen.findByRole('button', { name: 'common.retry' }));
    expect(await screen.findByText('df -h')).toBeTruthy();
    expect(screen.queryByText('uptime')).toBeNull();
    fireEvent.click(screen.getByText('scheduled.replaceScript'));
    await enterScript('printf replacement');
    fireEvent.click(screen.getByText('scheduled.keepScript'));
    fireEvent.change(screen.getByLabelText('scheduled.field.name'), { target: { value: 'Renamed' } });
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(updateScheduledTask).toHaveBeenCalledWith(5, expect.objectContaining({
      name: 'Renamed', taskType: 'disk', scriptTemplate: '', enabled: false,
    })));
  });

  it('converts a legacy task to a script task only when the replacement is saved', async () => {
    await editOriginalScript();
    fireEvent.click(screen.getByText('scheduled.replaceScript'));
    await enterScript('printf replacement');
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(updateScheduledTask).toHaveBeenCalledWith(5, expect.objectContaining({
      taskType: 'custom', scriptTemplate: 'printf replacement', enabled: false,
    })));
  });

  it('edits an existing snapshot without fetching or replacing it with a newer script', async () => {
    await editOriginalScript('df -h\n');
    expect(await screen.findByLabelText('Manual script')).toHaveProperty('value', 'df -h\n');
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(updateScheduledTask).toHaveBeenCalledWith(5, expect.objectContaining({
      taskType: 'disk', scriptTemplate: 'df -h\n', enabled: false,
    })));
    expect(getScript).not.toHaveBeenCalled();
    expect(getTemplates).not.toHaveBeenCalled();
  });

  it('requires concrete values before saving a parameterized script snapshot', async () => {
    const script = { id: 4, name: 'Environment', version: 2, content: 'echo {{ environment }}' };
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [script] } as never);
    vi.mocked(getScript).mockResolvedValue({ code: 200, data: script } as never);
    await openCreate();
    await fillCommonFields();
    await chooseScript('Environment · v2');
    await screen.findByText('scheduled.resolveParameters');
    const submit = screen.getByRole('button', { name: 'common.create' });
    expect(submit).toHaveProperty('disabled', true);
    fireEvent.click(screen.getByRole('button', { name: 'task.manualInput' }));
    const manual = await screen.findByLabelText('Manual script');
    expect(manual).toHaveProperty('value', script.content);
    fireEvent.click(submit);
    await screen.findByText('scheduled.resolveParameters');
    expect(createScheduledTask).not.toHaveBeenCalled();
    fireEvent.change(manual, { target: { value: 'echo staging' } });
    fireEvent.click(submit);
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledWith(expect.objectContaining({
      scriptTemplate: 'echo staging',
    })));
  });

  it('keeps a manual draft separate from the library and submits only the selected snapshot', async () => {
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [{ id: 4, name: 'Disk check', version: 2 }] } as never);
    vi.mocked(getScript).mockResolvedValue({ code: 200, data: { id: 4, name: 'Disk check', version: 3, content: 'df -h' } } as never);
    await openCreate();
    await fillCommonFields();
    expect(getTemplates).not.toHaveBeenCalled();
    expect(getScript).not.toHaveBeenCalled();
    expect(screen.queryByText('scheduled.builtInScript')).toBeNull();
    await enterScript('printf draft');
    fireEvent.click(screen.getByText('nav.script_library'));
    await chooseScript('Disk check · v2');
    expect(screen.queryByLabelText('Manual script')).toBeNull();
    expect((await screen.findByText('df -h')).closest('details')?.open).toBe(false);
    expect(screen.getAllByText('Disk check · v3').length).toBeGreaterThan(0);
    fireEvent.click(screen.getByText('task.manualInput'));
    expect((await screen.findByLabelText('Manual script') as HTMLTextAreaElement).value).toBe('printf draft');
    fireEvent.click(screen.getByText('nav.script_library'));
    await screen.findByText('df -h');
    expect(screen.queryByLabelText('Manual script')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'common.create' }));
    expect(getScript).toHaveBeenCalledExactlyOnceWith(4);
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledWith(expect.objectContaining({
      taskType: 'custom', scriptTemplate: 'df -h',
    })));
    await waitFor(() => expect(getScheduledTasks).toHaveBeenCalledTimes(2));
    fireEvent.click(screen.getByRole('button', { name: /scheduled\.createTask/ }));
    await waitFor(() => expect(screen.getByLabelText('scheduled.field.name')).toHaveProperty('value', ''));
    await screen.findByRole('combobox', { name: 'task.selectScript' });
    expect(screen.queryByText('df -h')).toBeNull();
    expect(getScript).toHaveBeenCalledExactlyOnceWith(4);
  });

  it('never submits an earlier or mismatched script while the current selection is unresolved', async () => {
    const first = { id: 3, name: 'First', version: 1 };
    const second = { id: 4, name: 'Second', version: 2 };
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [first, second] } as never);
    let finishFirst!: () => void;
    vi.mocked(getScript)
      .mockImplementationOnce(() => new Promise(resolve => {
        finishFirst = () => resolve({ code: 200, data: { ...first, content: 'old' } } as never);
      }))
      .mockResolvedValueOnce({ code: 200, data: { ...first, content: 'wrong' } } as never)
      .mockResolvedValueOnce({ code: 200, data: { ...second, content: 'uptime' } } as never);
    await openCreate();
    await fillCommonFields();
    await chooseScript('First · v1');
    const submit = screen.getByRole('button', { name: 'common.create' });
    await waitFor(() => expect(submit).toHaveProperty('disabled', true));
    await chooseScript('Second · v2');
    await screen.findByText('scheduled.scriptUnavailable');
    await act(async () => finishFirst());
    expect(submit).toHaveProperty('disabled', true);
    expect(screen.queryByText(/^(old|wrong)$/)).toBeNull();
    expect(createScheduledTask).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
    await screen.findByText('uptime');
    fireEvent.click(submit);
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledWith(expect.objectContaining({
      taskType: 'custom', scriptTemplate: 'uptime',
    })));
  });

  it('never falls back to a default script for an empty library or blank manual input', async () => {
    vi.mocked(getScriptList).mockRejectedValueOnce(new Error('offline'));
    await openCreate();
    await fillCommonFields();
    fireEvent.click(await screen.findByRole('button', { name: 'common.retry' }));
    await screen.findByText('scheduled.libraryEmpty');
    const submit = screen.getByRole('button', { name: 'common.create' });
    fireEvent.click(submit);
    await screen.findByText('task.pleaseSelectScript', { selector: '.ant-form-item-explain-error' });
    await enterScript('   ');
    fireEvent.click(submit);
    await screen.findByText('scheduled.scriptRequired');
    await waitFor(() => expect(document.activeElement).toBe(screen.getByLabelText('Manual script')));
    expect(createScheduledTask).not.toHaveBeenCalled();
  });

  it('links back to the exact schedule history and never substitutes another schedule', async () => {
    vi.mocked(getScheduledTasks).mockResolvedValue({ code: 200, message: '', data: [securityTask] });
    vi.mocked(getScheduledOccurrences).mockResolvedValueOnce({ code: 200, message: '', data: [] });
    const page = render(<AiScheduled historyId={98} />);
    expect(await screen.findByText('reports.postprocessStates.schedule_missing')).toBeTruthy();
    expect(getScheduledOccurrences).not.toHaveBeenCalled();
    page.rerender(<AiScheduled historyId={securityTask.id} />);
    expect(await screen.findByText('security.schedules.noOccurrence')).toBeTruthy();
    expect(getScheduledOccurrences).toHaveBeenCalledExactlyOnceWith(securityTask.id, 30);
  });

  it('requests the original scan beyond the recent page and filters unrelated results from older servers', async () => {
    vi.mocked(getScheduledTasks).mockResolvedValue({ code: 200, message: '', data: [securityTask] });
    vi.mocked(getScheduledOccurrences).mockResolvedValue({ code: 200, message: '', data: [
      { id: 'old', scheduledTaskId: 5, slotKey: 'security:old', state: 'PARTIAL', scanId: 7 },
      { id: 'new', scheduledTaskId: 5, slotKey: 'security:new', state: 'SENT', scanId: 11 },
    ] });
    render(<AiScheduled historyId={5} source={{ scanId: 7 }} />);
    expect(await screen.findByText('security.occurrenceState.PARTIAL')).toBeTruthy();
    expect(getScheduledOccurrences).toHaveBeenCalledExactlyOnceWith(5, 1, { scanId: 7 });
    expect(document.querySelector('a[href="/security/scans/7"]')).toBeTruthy();
    expect(document.querySelector('a[href="/security/scans/11"]')).toBeNull();
  });

  it('opens the exact report from a run and returns to the history after a failed load and retry', async () => {
    vi.mocked(getScheduledTasks).mockResolvedValue({ code: 200, message: '', data: [securityTask] });
    vi.mocked(getScheduledOccurrences).mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({
      code: 200, message: '', data: [
        { id: 'waiting', scheduledTaskId: 5, slotKey: 'new', state: 'SENT', createdAt: '2026-12-12T02:00:00' },
        { id: 'previous', scheduledTaskId: 5, slotKey: 'old', state: 'COMPLETED', createdAt: '2026-12-11T02:00:00', reportId: 37 },
      ],
    });
    vi.mocked(getInspectReport).mockResolvedValueOnce({ code: 200, message: '', data: {
      id: 37, scheduledTaskId: 5, taskName: securityTask.name, taskType: securityTask.taskType, targetSummary: 'web-1',
      status: 'success', createdAt: '2026-12-11T02:00:00', createdBy: 7, aiAnalysis: null, scriptOutput: 'Output for run 37',
    } });
    render(<AiScheduled />);
    fireEvent.click(await screen.findByRole('button', { name: 'scheduled.occurrence.title' }));
    expect(await screen.findByText('scheduled.occurrence.loadFailed')).toBeTruthy();
    expect(screen.queryByText('security.schedules.noOccurrence')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
    const link = await screen.findByRole('button', { name: 'reports.title #37' });
    expect(getScheduledOccurrences).toHaveBeenLastCalledWith(5, 30);
    expect(getInspectReport).not.toHaveBeenCalled();
    fireEvent.click(link);
    expect(await screen.findByText('Output for run 37')).toBeTruthy();
    expect(getInspectReport).toHaveBeenCalledExactlyOnceWith(37);
    const report = screen.getByText('Output for run 37').closest('[role="dialog"]')!;
    fireEvent.click(within(report as HTMLElement).getByRole('button', { name: /close/i }));
    await waitFor(() => expect(screen.queryByText('Output for run 37')).toBeNull());
    expect(screen.getByText('security.occurrenceState.SENT')).toBeTruthy();
  });

  it.each(['cancel', 'delete'])('requires a named confirmation before deleting a task: %s', async action => {
    vi.mocked(getScheduledTasks).mockResolvedValue({ code: 200, data: [securityTask] } as never);
    vi.mocked(deleteScheduledTask).mockResolvedValue({ code: 200 } as never);
    render(<AiScheduled />);
    fireEvent.click(await screen.findByRole('button', { name: /common\.actions/ }));
    fireEvent.click(await screen.findByRole('menuitem', { name: /common\.delete/ }));
    const dialog = within(await screen.findByRole('dialog'));
    expect(dialog.getByText(securityTask.name)).toBeTruthy();
    expect(deleteScheduledTask).not.toHaveBeenCalled();
    fireEvent.click(dialog.getByRole('button', { name: `common.${action}` }));
    if (action === 'cancel') expect(deleteScheduledTask).not.toHaveBeenCalled();
    else await waitFor(() => expect(deleteScheduledTask).toHaveBeenCalledExactlyOnceWith(securityTask.id));
  });

  it('saves a script-only schedule with no executor, analysis or notifications', async () => {
    await openCreate();
    await fillCommonFields('Script only');
    await enterScript('uptime');
    expect(screen.queryByRole('combobox', { name: 'scheduled.executionAccount' })).toBeNull();
    expect(screen.getByRole('switch', { name: 'reports.detail.aiAnalysis' }).getAttribute('aria-checked')).toBe('false');
    expect(screen.queryByRole('combobox', { name: 'scheduled.field.notifyChannels' })).toBeNull();
    expect(getUserList).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'common.create' }));
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledOnce());
    const [request] = vi.mocked(createScheduledTask).mock.calls[0];
    expect(request).toMatchObject({ taskType: 'custom', scriptTemplate: 'uptime', aiPrompt: '', notifyStrategy: 'none', notifyChannels: '' });
    expect(request).not.toHaveProperty('executionUserId');
  });
});

describe('security scan policy form', () => {
  it('serializes objective, severity, channels and events into security_policy_json', async () => {
    await openCreate();
    await fillCommonFields();
    await chooseSecurityTaskType();

    fireEvent.change(screen.getByLabelText('security.policy.objective'), {
      target: { value: 'Check SSH exposure' },
    });
    fireEvent.change(screen.getByLabelText('security.policy.scope'), {
      target: { value: 'Linux hosts' },
    });
    fireEvent.mouseDown(
      screen.getByRole('combobox', { name: 'security.policy.minimumSeverity' }),
    );
    fireEvent.click(
      await screen.findByText('security.severity.HIGH', {
        selector: '.ant-select-item-option-content',
      }),
    );
    fireEvent.mouseDown(
      screen.getByRole('combobox', { name: 'security.policy.channels' }),
    );
    fireEvent.click(
      await screen.findByText('scheduled.channel.inapp', {
        selector: '.ant-select-item-option-content',
      }),
    );

    fireEvent.click(screen.getByRole('button', { name: 'common.create' }));
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledTimes(1));

    const request = vi.mocked(createScheduledTask).mock.calls[0][0] as Parameters<
      typeof createScheduledTask
    >[0] & { securityPolicyJson?: string };
    expect(request.taskType).toBe('SECURITY_SCAN');
    expect(request.notifyStrategy).toBeUndefined();
    expect(request.notifyChannels).toBeUndefined();
    expect(request.scriptTemplate).toBeUndefined();
    expect(request.aiPrompt).toBeUndefined();
    expect(request.securityPolicyJson).toBeTruthy();

    expect(JSON.parse(request.securityPolicyJson as string)).toEqual({
      objective: 'Check SSH exposure',
      scope: 'Linux hosts',
      executionMode: 'BUILD',
      notifyPolicy: {
        minimumSeverity: 'HIGH',
        channels: ['inapp'],
        events: [
          'FINDING_NEW',
          'REOPENED',
          'NEEDS_REVIEW',
          'SCAN_FAILED',
          'SCAN_PARTIAL',
        ],
      },
    });
  });

  it('removes old routing when changing to a threshold and keeps explicitly disabled events', async () => {
    const policy = JSON.stringify({
      objective: 'Check SSH exposure',
      notifications: { channelsBySeverity: { HIGH: ['feishu'] }, events: [], customField: 'keep' },
    });
    vi.mocked(getScheduledTasks).mockResolvedValue({
      code: 200, message: '', data: [{ ...securityTask, securityPolicyJson: policy }],
    });
    render(<AiScheduled />);
    fireEvent.click(await screen.findByRole('button', { name: /common\.actions/ }));
    fireEvent.click(await screen.findByRole('menuitem', { name: /common\.edit/ }));
    fireEvent.click(await screen.findByText('security.schedUx.routing.modeThreshold'));
    await screen.findByRole('combobox', { name: 'security.policy.minimumSeverity' });
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(updateScheduledTask).toHaveBeenCalledOnce());
    const [, request] = vi.mocked(updateScheduledTask).mock.calls[0];
    const saved = JSON.parse(request.securityPolicyJson!);
    expect(saved).not.toHaveProperty('notifications');
    expect(saved.notifyPolicy).not.toHaveProperty('channelsBySeverity');
    expect(saved.notifyPolicy).toMatchObject({ events: [], customField: 'keep', minimumSeverity: 'MEDIUM' });
  });

  it('backfills an existing policy and preserves fields this form does not edit', async () => {
    vi.mocked(getScheduledTasks).mockResolvedValue({
      code: 200,
      data: [securityTask],
    } as never);

    render(<AiScheduled />);
    const name = await screen.findByText('Nightly security scan');
    const row = name.closest('tr');
    expect(row).not.toBeNull();
    fireEvent.click(
      within(row as HTMLElement).getByRole('button', { name: /common\.actions/ }),
    );
    fireEvent.click(await screen.findByRole('menuitem', { name: /common\.edit/ }));

    const objective = (await screen.findByLabelText(
      'security.policy.objective',
    )) as HTMLTextAreaElement;
    expect(objective.value).toBe('Check SSH exposure');
    expect(screen.getByText('Review model')).toBeTruthy();
    expect(screen.getByRole('radio', { name: 'workspace.reasoningEffort.low' })).toHaveProperty('checked', true);
    fireEvent.click(screen.getByText('workspace.reasoningEffort.medium'));
    expect(screen.getByText('scheduled.channel.inapp')).toBeTruthy();
    expect(screen.getByText('scheduled.channel.feishu')).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(updateScheduledTask).toHaveBeenCalledTimes(1));

    const [, request] = vi.mocked(updateScheduledTask).mock.calls[0];
    expect(request.definitionVersion).toBe(6);
    const parsed = JSON.parse(
      (request as typeof request & { securityPolicyJson: string }).securityPolicyJson,
    );
    expect(parsed.objective).toBe('Check SSH exposure');
    expect(parsed.scope).toBe('Linux hosts');
    expect(parsed.provider).toBe('provider-a');
    expect(parsed.model).toBe('m1');
    expect(parsed.reasoningEffort).toBe('medium');
    expect(parsed.executionMode).toBe('BUILD');
    expect(parsed.notifyPolicy).toEqual({
      minimumSeverity: 'MEDIUM',
      channels: ['inapp', 'feishu'],
      events: ['FINDING_NEW'],
      customField: 'keep-me',
    });
  });

  it('opts into AI analysis and a notification strategy for a scheduled script', async () => {
    await openCreate();
    await fillCommonFields('Legacy script plan');
    await enterScript('df -h');

    expect(screen.queryByTestId('security-policy-section')).toBeNull();
    fireEvent.click(screen.getByRole('switch', { name: 'reports.detail.aiAnalysis' }));
    fireEvent.mouseDown(await screen.findByRole('combobox', { name: 'workspaceModels.formLabel' }));
    fireEvent.click(await screen.findByText('Review model'));
    fireEvent.click(screen.getByText('workspace.reasoningEffort.high'));
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'scheduled.field.notifyStrategy' }));
    const alertPolicy = await screen.findByRole('option', { name: 'scheduled.field.notifyStrategyOnAlert' });
    await waitFor(() => expect(alertPolicy.getAttribute('aria-disabled')).not.toBe('true'));
    fireEvent.click(alertPolicy);
    fireEvent.mouseDown(
      await screen.findByRole('combobox', { name: 'scheduled.field.notifyChannels' }),
    );
    fireEvent.click(await screen.findByText('scheduled.channel.feishu', {
      selector: '.ant-select-item-option-content',
    }));
    expect(
      screen.queryByText('scheduled.channel.inapp', {
        selector: '.ant-select-item-option-content',
      }),
    ).toBeNull();
    fireEvent.change(screen.getByLabelText('scheduled.field.aiPrompt'), {
      target: { value: 'legacy prompt' },
    });

    await chooseSecurityTaskType();
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'scheduled.field.taskType' }));
    fireEvent.click(await screen.findByText('scheduled.taskType.custom', { selector: '.ant-select-item-option-content' }));
    expect((await screen.findByLabelText('scheduled.field.aiPrompt') as HTMLTextAreaElement).value).toBe('legacy prompt');
    fireEvent.click(screen.getByRole('button', { name: 'common.create' }));
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledTimes(1));

    const request = vi.mocked(createScheduledTask).mock.calls[0][0];
    expect(request.taskType).toBe('custom');
    expect(request.scriptTemplate).toBe('df -h');
    expect(request.notifyStrategy).toBe('on_alert');
    expect(request.notifyChannels).toBe('feishu');
    expect(request.aiPrompt).toBe('legacy prompt');
    expect(request).toMatchObject({ provider: 'provider-a', model: 'm1', reasoningEffort: 'high' });
    expect(
      Object.prototype.hasOwnProperty.call(request, 'securityPolicyJson'),
    ).toBe(false);
  });

  it('shows the no-channel notice and never invents channel options', async () => {
    vi.mocked(getAiConfig).mockResolvedValue({
      code: 200,
      data: { channels: {} },
    } as never);

    await openCreate();
    await chooseSecurityTaskType();

    expect(screen.getAllByText('security.policy.noChannels').length).toBeGreaterThan(0);
    fireEvent.mouseDown(
      screen.getByRole('combobox', { name: 'security.policy.channels' }),
    );
    expect(
      await screen.findByText('scheduled.channel.inapp', {
        selector: '.ant-select-item-option-content',
      }),
    ).toBeTruthy();
    expect(
      screen.queryByText('scheduled.channel.telegram', {
        selector: '.ant-select-item-option-content',
      }),
    ).toBeNull();
    expect(
      screen.queryByText('scheduled.channel.feishu', {
        selector: '.ant-select-item-option-content',
      }),
    ).toBeNull();
  });

  it('opens the SECURITY_SCAN form from the existing task page query', async () => {
    window.history.pushState({}, '', '/ai/scheduled?taskType=SECURITY_SCAN&create=1');
    render(<AiScheduled />);

    expect(await screen.findByTestId('security-policy-section')).toBeTruthy();
  });
});

describe('schedule request ownership', () => {
  const link = '/ai/inspection?tab=schedules&taskType=SECURITY_SCAN&';

  it.each(['edit=05', 'edit=5e0', 'edit=9007199254740993', 'edit=5&edit=6', 'create=1&edit=5',
    'create=1&create=1', 'edit=5&history=5', 'taskType=SECURITY_SCAN&edit=5'])('ignores ambiguous or noncanonical links: %s', async query => {
    window.history.pushState({}, '', link + query);
    render(<AiScheduled />);
    await screen.findByText('scheduled.noTasks');
    expect(getScheduledTask).not.toHaveBeenCalled();
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it.each([{ id: 8 }, { taskType: 'custom' }, { taskType: 'security_scan' }, { createdBy: 8 }])(
    'rejects a linked detail for a different id, type or creator: %o', async mismatch => {
      window.history.pushState({}, '', link + 'edit=5');
      const detail = delayed<AiScheduledTask>();
      vi.mocked(getScheduledTask).mockReturnValueOnce(detail.response);
      render(<AiScheduled />);
      expect(getScheduledTask).toHaveBeenCalledExactlyOnceWith(5);
      await act(async () => detail.finish({ ...securityTask, ...mismatch }));
      expect(screen.queryByRole('dialog')).toBeNull();
      expect(updateScheduledTask).not.toHaveBeenCalled();
    },
  );

  it('keeps a manually opened draft when the linked task arrives late', async () => {
    window.history.pushState({}, '', link + 'edit=5');
    const detail = delayed<AiScheduledTask>();
    vi.mocked(getScheduledTask).mockReturnValueOnce(detail.response);
    await openCreate();
    expect(getScheduledTask).toHaveBeenCalledExactlyOnceWith(5);
    fireEvent.change(screen.getByLabelText('scheduled.field.name'), { target: { value: 'Manual draft' } });
    await act(async () => detail.finish(securityTask));
    expect(screen.getByLabelText('scheduled.field.name')).toHaveProperty('value', 'Manual draft');
    expect(screen.queryByTestId('security-policy-section')).toBeNull();
  });

  it('keeps the newest routed edit and retranslates selected channels without reloading or replacing it', async () => {
    window.history.pushState({}, '', link + 'edit=5');
    const detail = delayed<AiScheduledTask>();
    vi.mocked(getScheduledTask).mockReturnValueOnce(detail.response).mockResolvedValueOnce({
      code: 200, message: '', data: { ...securityTask, id: 6, name: 'Newer scan' },
    });
    const page = render(<AiScheduled />);
    await act(async () => {
      window.history.pushState({}, '', link + 'edit=6');
      window.dispatchEvent(new PopStateEvent('popstate'));
    });
    await screen.findByText('scheduled.channel.feishu');
    expect(getScheduledTask).toHaveBeenLastCalledWith(6);
    fireEvent.change(screen.getByLabelText('scheduled.field.name'), { target: { value: 'Edited scan' } });
    await act(async () => detail.finish(securityTask));
    locale.prefix = 'translated.';
    page.rerender(<AiScheduled />);
    expect(await screen.findByText('translated.scheduled.channel.feishu')).toBeTruthy();
    expect(screen.getByLabelText('translated.scheduled.field.name')).toHaveProperty('value', 'Edited scan');
    expect(getAiConfig).toHaveBeenCalledOnce();
    expect(getScheduledTask).toHaveBeenCalledTimes(2);
  });

  it('drops prior account lists and targets even when their responses complete last', async () => {
    const list = delayed<AiScheduledTask[]>();
    const hosts = delayed<Awaited<ReturnType<typeof getHostList>>['data']>();
    vi.mocked(getScheduledTasks).mockReturnValueOnce(list.response);
    vi.mocked(getHostList).mockReturnValueOnce(hosts.response);
    vi.mocked(getClusterList).mockRejectedValue(new Error('offline'));
    const page = render(<AiScheduled />);
    page.rerender(<AiScheduled userId={8} />);
    await screen.findByText('scheduled.noTasks');
    await act(async () => {
      list.finish([securityTask]);
      hosts.finish([]);
    });
    expect(screen.queryByText(securityTask.name)).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /scheduled\.createTask/ }));
    await screen.findByLabelText('scheduled.field.name');
    await fillCommonFields();
  });

  it('serializes changes per row and ignores a late completion for a replaced definition', async () => {
    const second = { ...securityTask, id: 6, enabled: false, name: 'Second' };
    const disable = delayed<null>();
    const enable = delayed<null>();
    vi.mocked(disableScheduledTask).mockReturnValueOnce(disable.response);
    vi.mocked(enableScheduledTask).mockReturnValueOnce(enable.response);
    vi.mocked(getScheduledTasks).mockResolvedValueOnce({ code: 200, message: '', data: [securityTask, second] })
      .mockResolvedValue({ code: 200, message: '', data: [
        { ...securityTask, definitionVersion: 7, name: 'Replaced' }, { ...second, enabled: true },
      ] });
    const success = vi.spyOn(message, 'success');
    render(<AiScheduled />);
    const toggle = await screen.findByRole('switch', { name: /Nightly security scan/ });
    fireEvent.click(toggle);
    fireEvent.click(toggle);
    expect(disableScheduledTask).toHaveBeenCalledExactlyOnceWith(5);
    expect(within(toggle.closest('tr')!).getByRole('button', { name: 'scheduled.runNow' })).toHaveProperty('disabled', true);
    fireEvent.click(screen.getByRole('switch', { name: /Second/ }));
    expect(enableScheduledTask).toHaveBeenCalledExactlyOnceWith(6);
    await act(async () => enable.finish(null));
    await screen.findByText('Replaced');
    await act(async () => disable.finish(null));
    expect(success).toHaveBeenCalledExactlyOnceWith('scheduled.enableSuccess');
    expect(getScheduledTasks).toHaveBeenCalledTimes(2);
    expect(screen.getByRole('switch', { name: /Replaced/ })).toHaveProperty('disabled', false);
  });

  it('rechecks the confirmed row after a delayed list refresh before deleting', async () => {
    const list = delayed<AiScheduledTask[]>();
    vi.mocked(getScheduledTasks).mockResolvedValueOnce({ code: 200, message: '', data: [securityTask] }).mockReturnValueOnce(list.response);
    render(<AiScheduled />);
    const refresh = screen.getByRole('button', { name: 'common.refresh' });
    fireEvent.click(await screen.findByRole('button', { name: /common\.actions/ }));
    fireEvent.click(await screen.findByRole('menuitem', { name: /common\.delete/ }));
    const dialog = within(await screen.findByRole('dialog'));
    fireEvent.click(refresh);
    await act(async () => list.finish([{ ...securityTask, definitionVersion: 7, name: 'Replacement' }]));
    await screen.findByText('Replacement');
    await act(async () => { fireEvent.click(dialog.getByRole('button', { name: 'common.delete' })); });
    expect(deleteScheduledTask).not.toHaveBeenCalled();
  });

  it('locks before validation and suppresses a late save success after epoch replacement', async () => {
    const save = delayed<AiScheduledTask>();
    vi.mocked(updateScheduledTask).mockReturnValueOnce(save.response);
    const success = vi.spyOn(message, 'success');
    await editOriginalScript('uptime');
    await screen.findByLabelText('Manual script');
    const submit = await screen.findByRole('button', { name: 'common.save' });
    await act(async () => { submit.click(); submit.click(); });
    await waitFor(() => expect(updateScheduledTask).toHaveBeenCalledOnce());
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'common.cancel' }).disabled).toBe(true);
    await act(async () => clearSession());
    expect(screen.queryByRole('dialog')).toBeNull();
    await act(async () => save.finish(securityTask));
    expect(success).not.toHaveBeenCalled();
    expect(getScheduledTasks).toHaveBeenCalledOnce();
  });
});
