import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import {
  confirmHostBatch, continueHostBatch, getHostBatch, listHostBatches, previewHostBatch, recoverHostBatchConfirmation, retryHostBatch,
  type HostBatchPreview, type HostBatchReceipt,
} from '../../../api/hostBatchOperations';
import type { HostCredentialVO } from '../../../types';
import { inventoryAuditFor } from '../../../i18n/inventoryAudit';
import { inventoryBatchExperienceFor } from '../../../i18n/inventoryBatchExperience';
import english from '../../../i18n/locales/en-US.json';
import { useHostBatchActions } from './HostBatchActions';

vi.mock('../../../api/hostBatchOperations', async (importOriginal) => ({
  ...await importOriginal<typeof import('../../../api/hostBatchOperations')>(),
  previewHostBatch: vi.fn(),
  confirmHostBatch: vi.fn(),
  listHostBatches: vi.fn(),
  getHostBatch: vi.fn(),
  continueHostBatch: vi.fn(),
  recoverHostBatchConfirmation: vi.fn(),
  retryHostBatch: vi.fn(),
}));

const i18n = createInstance();
const online = {
  agentId: 'ag_one', agentStatus: 1, ip: '10.0.0.1', hostName: 'Same hostname',
  id: 31, generation: 1, runtime: { heartbeatInterval: 30, logLevel: 'info' },
} as HostCredentialVO;
const offline = {
  ...online, agentId: 'ag_two', agentStatus: 0, ip: '10.0.0.2', id: null,
  runtime: { heartbeatInterval: 60, logLevel: 'debug' },
} as HostCredentialVO;
const pending = {
  ...online, agentId: null, agentStatus: null, ip: '10.0.0.3', id: 32, runtime: null,
} as HostCredentialVO;
const baseTargets = [{
  agentId: online.agentId, label: online.hostName!, ip: online.ip, applicability: 'EXECUTABLE', canary: false,
}, {
  agentId: offline.agentId, label: offline.hostName!, ip: offline.ip, applicability: 'EXECUTABLE', canary: false,
}] as const;
const configPreview: HostBatchPreview = {
  id: 'preview-1', action: 'UPDATE_CONFIG', expiresAt: '2026-12-10T12:00:00Z', values: { heartbeatInterval: 90 },
  targets: [...baseTargets],
};
const configReceipt: HostBatchReceipt = {
  id: 'preview-1', action: 'UPDATE_CONFIG', createdAt: '2026-12-09T12:00:00Z', values: { heartbeatInterval: 90 },
  targets: [
    { ...baseTargets[0], status: 'ACCEPTED', retryable: false },
    { ...baseTargets[1], status: 'AWAITING_ONLINE', retryable: false },
  ],
  canContinue: false,
};
const ok = <T,>(data: T) => ({ code: 200, message: 'success', data });

function view(selected: HostCredentialVO[], selectedMatching = selected) {
  return <I18nextProvider i18n={i18n}>
    <BatchActionsFixture selected={selected} selectedMatching={selectedMatching} />
  </I18nextProvider>;
}

function BatchActionsFixture({ selected, selectedMatching }: { selected: HostCredentialVO[]; selectedMatching: HostCredentialVO[] }) {
  const { controls, dialogs, openHistory } = useHostBatchActions({ selected, selectedMatching, ready: true });
  return <>
    {controls}
    <button onClick={openHistory}>{inventoryBatchExperienceFor('en-US').history}</button>
    {dialogs}
  </>;
}

const button = (name: string) => screen.getByRole('button', { name }) as HTMLButtonElement;
const click = (name: string) => fireEvent.click(button(name));

beforeAll(async () => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
  await i18n.init({
    lng: 'en-US',
    resources: {
      'en-US': { translation: {
        ...english, inventoryAudit: inventoryAuditFor('en-US'), inventoryBatchExperience: inventoryBatchExperienceFor('en-US'),
      } },
    },
  });
});
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getHostBatch).mockResolvedValue(ok(configReceipt));
});
afterEach(cleanup);

describe('host batch operations', () => {
  it('requires explicit scope for hidden selections and submits only changed configuration fields', async () => {
    vi.mocked(previewHostBatch).mockResolvedValue(ok(configPreview));
    vi.mocked(confirmHostBatch).mockResolvedValue(ok(configReceipt));
    render(view([online, offline], [online]));
    click('Send Agent configuration');
    expect(button('Review targets').disabled).toBe(true);
    fireEvent.click(screen.getByRole('radio', { name: 'All selected rows (2)' }));
    expect(screen.getByPlaceholderText('Varies by host')).toBeTruthy();
    expect(screen.getByText('Varies by host')).toBeTruthy();
    expect(screen.getByText('IP: 10.0.0.1')).toBeTruthy();
    expect(screen.getByText('IP: 10.0.0.2')).toBeTruthy();
    expect(screen.getByText('Agent ID: ag_two')).toBeTruthy();
    fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '90' } });
    click('Review targets');

    await waitFor(() => expect(previewHostBatch).toHaveBeenCalledExactlyOnceWith({
      action: 'UPDATE_CONFIG', targets: [{ agentId: 'ag_one' }, { agentId: 'ag_two' }], values: { heartbeatInterval: 90 },
    }));
    expect(await screen.findByText('Eligible (2)')).toBeTruthy();
    click('Send Agent configuration (2)');
    expect(await screen.findByText('Pending application when online')).toBeTruthy();
    expect(screen.getByText('Accepted')).toBeTruthy();
    expect(confirmHostBatch).toHaveBeenCalledExactlyOnceWith('preview-1');
  });

  it('includes disabled targets in preflight review and blocks stale confirmation until a fresh preflight', async () => {
    const preview: HostBatchPreview = {
      ...configPreview, action: 'UNINSTALL', values: {},
      targets: [
        baseTargets[0],
        { ...baseTargets[1], applicability: 'MANUAL', reason: 'MANUAL_UNINSTALL_REQUIRED' },
        { credentialId: 32, label: 'Same hostname', ip: pending.ip, applicability: 'BLOCKED', canary: false, reason: 'ACTIVE_TASKS' },
      ],
    };
    vi.mocked(previewHostBatch).mockResolvedValue(ok(preview));
    vi.mocked(confirmHostBatch).mockResolvedValue({
      code: 409, message: 'do not display curl with token', errorCode: 'BATCH_PREVIEW_STALE', data: null,
    });
    render(view([online, offline, pending], [online]));
    click('Batch operations');
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Uninstall Agents and remove records' }));
    fireEvent.click(screen.getByRole('radio', { name: 'All selected rows (3)' }));
    click('Review targets');
    expect(await screen.findByText('Requires manual handling (1)')).toBeTruthy();
    expect(screen.getByText('Active tasks are blocking this operation.')).toBeTruthy();
    expect(screen.getByText('Connection record ID: 32')).toBeTruthy();
    click('Uninstall Agents and remove records (1)');
    expect(await screen.findByText('Targets or their eligibility changed. Review the latest preflight before confirming.')).toBeTruthy();
    expect(button('Uninstall Agents and remove records (1)').disabled).toBe(true);
    expect(screen.queryByText(/curl|token/)).toBeNull();
    click('Run preflight again');
    expect(button('Review targets').disabled).toBe(false);
    vi.mocked(previewHostBatch).mockResolvedValue(ok({
      ...preview, id: 'preview-2', targets: [
        { ...preview.targets[0], applicability: 'BLOCKED', reason: 'ACTIVE_TASKS' },
        ...preview.targets.slice(1),
      ],
    }));
    click('Review targets');
    expect(await screen.findByText('Changed since preflight')).toBeTruthy();
    expect(button('Uninstall Agents and remove records (0)').disabled).toBe(true);
    expect(confirmHostBatch).toHaveBeenCalledOnce();
  });

  it('invalidates a matching-scope preview if the selected matching identities change', async () => {
    vi.mocked(previewHostBatch).mockResolvedValue(ok({ ...configPreview, targets: [baseTargets[0]] }));
    const { rerender } = render(view([online, offline], [online]));
    click('Send Agent configuration');
    fireEvent.click(screen.getByRole('radio', { name: 'Selected rows in the current results (1)' }));
    fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '90' } });
    click('Review targets');
    expect(await screen.findByText('Eligible (1)')).toBeTruthy();
    expect(previewHostBatch).toHaveBeenCalledWith(expect.objectContaining({ targets: [{ agentId: 'ag_one' }] }));
    rerender(view([online, offline], [offline]));
    expect(await screen.findByText('The selected targets changed or the inventory is unavailable. Go back and review the current selection.')).toBeTruthy();
    expect(button('Send Agent configuration (1)').disabled).toBe(true);
    expect(confirmHostBatch).not.toHaveBeenCalled();
  });

  it('reopens a saved receipt with no selection and retries only server-known safe targets with a new confirmation', async () => {
    const receipt: HostBatchReceipt = {
      ...configReceipt, targets: [
        { ...baseTargets[0], status: 'FAILED', retryable: true, reason: 'PROVISION_FAILED' },
        { ...baseTargets[1], status: 'UNKNOWN', retryable: true, reason: 'private-command-value' },
      ],
    };
    vi.mocked(listHostBatches).mockResolvedValue(ok([receipt]));
    vi.mocked(getHostBatch).mockResolvedValue(ok(receipt));
    vi.mocked(retryHostBatch).mockResolvedValue(ok({ ...configPreview, id: 'retry-1', targets: [baseTargets[0]] }));
    vi.mocked(confirmHostBatch).mockResolvedValue(ok({ ...receipt, id: 'retry-1' }));
    render(view([]));

    click('Batch task history');
    fireEvent.click(await screen.findByRole('button', { name: 'View task' }));
    expect(await screen.findByText('Outcome unknown')).toBeTruthy();
    await waitFor(() => expect(button('Review safe retries').disabled).toBe(false));
    expect(getHostBatch).toHaveBeenCalledWith('preview-1');
    expect(screen.queryByText('private-command-value')).toBeNull();
    click('Review safe retries');
    expect(await screen.findByText('Only targets the server confirmed safe to try again are included.')).toBeTruthy();
    expect(screen.queryByText('Agent ID: ag_two')).toBeNull();
    expect(confirmHostBatch).not.toHaveBeenCalled();
    click('Send Agent configuration (1)');
    expect(confirmHostBatch).toHaveBeenCalledExactlyOnceWith('retry-1');
  });

  it('checks the original approval after an interrupted confirmation without creating a new preview', async () => {
    vi.mocked(previewHostBatch).mockResolvedValue(ok(configPreview));
    vi.mocked(confirmHostBatch).mockRejectedValue(new Error('connection lost'));
    vi.mocked(recoverHostBatchConfirmation).mockResolvedValue(ok(configReceipt));
    render(view([online, offline]));
    click('Send Agent configuration');
    fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '90' } });
    click('Review targets');
    await screen.findByText('Eligible (2)');
    click('Send Agent configuration (2)');
    expect(await screen.findByText('No confirmation was received. Check the original approval before taking further action.')).toBeTruthy();
    expect(recoverHostBatchConfirmation).not.toHaveBeenCalled();
    click('Check original approval');
    expect(await screen.findByText('Pending application when online')).toBeTruthy();
    expect(recoverHostBatchConfirmation).toHaveBeenCalledExactlyOnceWith('preview-1', true);
    expect(previewHostBatch).toHaveBeenCalledOnce();
  });

  it('offers fresh approval after a grant change without offering to resume claimed work', async () => {
    const receipt: HostBatchReceipt = {
      ...configReceipt,
      canResumePending: false,
      targets: [
        { ...baseTargets[0], status: 'FAILED', retryable: true, reason: 'BATCH_APPROVAL_SESSION_CHANGED' },
        { ...baseTargets[1], status: 'PENDING', retryable: false },
      ],
    };
    vi.mocked(listHostBatches).mockResolvedValue(ok([receipt]));
    vi.mocked(getHostBatch).mockResolvedValue(ok(receipt));
    vi.mocked(retryHostBatch).mockResolvedValue(ok({ ...configPreview, id: 'retry-2', targets: [baseTargets[0]] }));
    render(view([]));

    click('Batch task history');
    fireEvent.click(await screen.findByRole('button', { name: 'View task' }));
    expect(await screen.findByText('This target was not dispatched. Review and approve it again in the current session.')).toBeTruthy();
    await waitFor(() => expect(button('Review safe retries').disabled).toBe(false));
    expect(screen.queryByRole('button', { name: 'Resume pending dispatch' })).toBeNull();
    click('Review safe retries');
    expect(await screen.findByText('Only targets the server confirmed safe to try again are included.')).toBeTruthy();
    expect(screen.queryByText('Agent ID: ag_two')).toBeNull();
    expect(confirmHostBatch).not.toHaveBeenCalled();
  });

  it('separates address settings and holds remaining hosts until canary verification and another grant', async () => {
    const address = 'https://new.example.test';
    const preview: HostBatchPreview = {
      ...configPreview, action: 'MIGRATE_CONNECTION', values: { targetUrl: address }, suggestedUrl: 'https://recommended.example.test',
      targets: [{ ...baseTargets[0], canary: true, currentUrl: 'https://old.example.test' }, baseTargets[1]],
    };
    const waiting: HostBatchReceipt = {
      ...configReceipt, action: 'MIGRATE_CONNECTION', values: preview.values,
      targets: [{ ...preview.targets[0], status: 'UNKNOWN', retryable: false }, { ...preview.targets[1], status: 'HELD', retryable: false }],
    };
    const verified: HostBatchReceipt = {
      ...waiting, canContinue: true, targets: [{ ...waiting.targets[0], status: 'COMPLETED' }, waiting.targets[1]],
    };
    const expanded: HostBatchReceipt = {
      ...verified, canContinue: false, targets: [verified.targets[0], { ...verified.targets[1], status: 'ACCEPTED' }],
    };
    vi.mocked(previewHostBatch).mockResolvedValue(ok(preview));
    vi.mocked(confirmHostBatch).mockResolvedValue(ok(waiting));
    vi.mocked(getHostBatch).mockResolvedValue(ok(waiting));
    vi.mocked(continueHostBatch)
      .mockImplementationOnce(async () => {
        vi.mocked(getHostBatch).mockResolvedValue(ok({
          ...expanded, targets: [expanded.targets[0], { ...expanded.targets[1], status: 'PENDING' }],
        }));
        throw new Error('connection lost');
      })
      .mockImplementationOnce(async () => {
        vi.mocked(getHostBatch).mockResolvedValue(ok(expanded));
        return ok(expanded);
      });
    render(view([online, offline]));
    click('Send Agent configuration');
    fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '90' } });
    fireEvent.click(screen.getByRole('tab', { name: 'Connection settings' }));
    fireEvent.change(screen.getByLabelText('New service address'), { target: { value: address } });
    click('Review targets');
    expect(await screen.findByText('Verified current address: Not verified')).toBeTruthy();
    expect(screen.getByText('Platform-recommended address: https://recommended.example.test')).toBeTruthy();
    expect(previewHostBatch).toHaveBeenCalledWith(expect.objectContaining({ action: 'MIGRATE_CONNECTION', values: { targetUrl: address } }));
    click('Migrate service address for 2 Agent(s)');
    expect(await screen.findByText('Held for canary verification')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Review remaining targets' })).toBeNull();
    expect(continueHostBatch).not.toHaveBeenCalled();

    vi.mocked(getHostBatch).mockResolvedValue(ok(verified));
    await waitFor(() => expect(button('Refresh task').className).not.toContain('ant-btn-loading'));
    click('Refresh task');
    fireEvent.click(await screen.findByRole('button', { name: 'Review remaining targets' }));
    expect(within(screen.getByRole('dialog')).getByText('Agent ID: ag_two')).toBeTruthy();
    expect(screen.queryByText('Agent ID: ag_one')).toBeNull();
    expect(continueHostBatch).not.toHaveBeenCalled();
    click('Approve migration for 1 remaining Agent(s)');
    expect(await screen.findByText('No confirmation of the expansion was received. Check the original expansion approval before taking further action.')).toBeTruthy();
    expect(continueHostBatch).toHaveBeenCalledExactlyOnceWith('preview-1');
    click('Check expansion approval');
    await waitFor(() => expect(continueHostBatch).toHaveBeenCalledTimes(2));
    expect(continueHostBatch).toHaveBeenLastCalledWith('preview-1');
    expect(await screen.findByText('Awaiting verification')).toBeTruthy();
  });
});
