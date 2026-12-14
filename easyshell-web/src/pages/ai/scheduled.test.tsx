import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import AiScheduled from './scheduled';
import {
  createScheduledTask,
  deleteScheduledTask,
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
import { getScriptList } from '../../api/script';
import { getUserDirectory, getUserList } from '../../api/system';
import { getMe } from '../../api/auth';
import type { AiScheduledTask } from '../../types';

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
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn() }));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn() }));
vi.mock('../../api/script', () => ({ getScriptList: vi.fn() }));
vi.mock('../../api/system', () => ({ getUserDirectory: vi.fn(), getUserList: vi.fn() }));
vi.mock('../../api/auth', () => ({ getMe: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key, i18n: { language: 'zh-CN', resolvedLanguage: 'zh-CN' } }) }));
vi.mock('@uiw/react-codemirror', () => ({ default: ({ value, onChange }: { value: string; onChange: (value: string) => void }) =>
  <textarea aria-label="Manual script" value={value} onChange={event => onChange(event.target.value)} /> }));
vi.mock('react-js-cron', () => ({ Cron: () => null }));

const securityPolicyJson = JSON.stringify({
  objective: 'Check SSH exposure',
  scope: 'Linux hosts',
  provider: 'provider-a',
  notifyPolicy: {
    minimumSeverity: 'MEDIUM',
    channels: ['inapp', 'feishu'],
    events: ['FINDING_NEW'],
    customField: 'keep-me',
  },
});

const securityTask = {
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
  vi.mocked(getMe).mockResolvedValue({
    code: 200,
    message: '',
    data: { id: 7 },
  } as never);
  vi.mocked(getScheduledTask).mockResolvedValue({ code: 200, data: securityTask } as never);
  vi.mocked(createScheduledTask).mockResolvedValue({ code: 200, data: securityTask } as never);
  vi.mocked(updateScheduledTask).mockResolvedValue({ code: 200, data: securityTask } as never);
});

afterEach(() => {
  cleanup();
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

describe('scheduled script options', () => {
  it('keeps a manual draft separate from the library and submits only the selected snapshot', async () => {
    vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [{ id: 4, name: 'Disk check', version: 2, content: 'df -h' }] } as never);
    await openCreate();
    await fillCommonFields();
    fireEvent.click(screen.getByText('task.manualInput'));
    fireEvent.change(await screen.findByLabelText('Manual script'), { target: { value: 'printf draft' } });
    fireEvent.click(screen.getByText('nav.script_library'));
    const library = await screen.findByRole('combobox', { name: 'task.selectScript' });
    expect(screen.queryByLabelText('Manual script')).toBeNull();
    fireEvent.mouseDown(library);
    fireEvent.click(await screen.findByText('Disk check · v2', { selector: '.ant-select-item-option-content' }));
    expect((await screen.findByText('df -h')).closest('details')?.open).toBe(false);
    fireEvent.click(screen.getByText('task.manualInput'));
    expect((await screen.findByLabelText('Manual script') as HTMLTextAreaElement).value).toBe('printf draft');
    fireEvent.click(screen.getByText('nav.script_library'));
    await screen.findByText('df -h');
    expect(screen.queryByLabelText('Manual script')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'common.create' }));
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledWith(expect.objectContaining({ scriptTemplate: 'df -h' })));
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
    expect(screen.queryByRole('combobox', { name: 'scheduled.executionAccount' })).toBeNull();
    expect(screen.getByRole('switch', { name: 'reports.detail.aiAnalysis' }).getAttribute('aria-checked')).toBe('false');
    expect(screen.queryByRole('combobox', { name: 'scheduled.field.notifyChannels' })).toBeNull();
    expect(getUserList).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'common.create' }));
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledOnce());
    const [request] = vi.mocked(createScheduledTask).mock.calls[0];
    expect(request).toMatchObject({ aiPrompt: '', notifyStrategy: 'none', notifyChannels: '' });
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
    expect(screen.getByText('scheduled.channel.inapp')).toBeTruthy();
    expect(screen.getByText('scheduled.channel.feishu')).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(updateScheduledTask).toHaveBeenCalledTimes(1));

    const [, request] = vi.mocked(updateScheduledTask).mock.calls[0];
    const parsed = JSON.parse(
      (request as typeof request & { securityPolicyJson: string }).securityPolicyJson,
    );
    expect(parsed.objective).toBe('Check SSH exposure');
    expect(parsed.scope).toBe('Linux hosts');
    expect(parsed.provider).toBe('provider-a');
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

    expect(screen.queryByTestId('security-policy-section')).toBeNull();
    fireEvent.click(screen.getByRole('switch', { name: 'reports.detail.aiAnalysis' }));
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
    fireEvent.click(await screen.findByText('scheduled.taskType.inspect', { selector: '.ant-select-item-option-content' }));
    expect((await screen.findByLabelText('scheduled.field.aiPrompt') as HTMLTextAreaElement).value).toBe('legacy prompt');
    fireEvent.click(screen.getByRole('button', { name: 'common.create' }));
    await waitFor(() => expect(createScheduledTask).toHaveBeenCalledTimes(1));

    const request = vi.mocked(createScheduledTask).mock.calls[0][0];
    expect(request.taskType).toBe('inspect');
    expect(request.notifyStrategy).toBe('on_alert');
    expect(request.notifyChannels).toBe('feishu');
    expect(request.aiPrompt).toBe('legacy prompt');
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
