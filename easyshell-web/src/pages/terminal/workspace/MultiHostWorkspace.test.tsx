import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import MultiHostWorkspace from './MultiHostWorkspace';
import { getHostList } from '../../../api/host';
import { getClusterDetail, getClusterList } from '../../../api/cluster';
import type { Agent, ClusterVO } from '../../../types';

vi.mock('../../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../../api/cluster', () => ({ getClusterList: vi.fn(), getClusterDetail: vi.fn() }));
vi.mock('../components/TerminalInstance', () => ({
  default: ({ agentId, onStatusChange }: { agentId: string; onStatusChange: (id: string, state: string) => void }) => (
    <div data-testid={`terminal-instance-${agentId}`} onClick={() => onStatusChange(agentId, 'disconnected')}>terminal {agentId}</div>
  ),
}));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

function host(index: number): Agent {
  return {
    id: `agent-${index}`,
    hostname: `host-${index}`,
    ip: `10.0.0.${index}`,
    status: 1,
  } as Agent;
}

function Location() {
  const location = useLocation();
  return <output data-testid="workspace-location">{location.pathname}{location.search}</output>;
}

function renderWorkspace(hosts: Agent[], clusters: ClusterVO[] = []) {
  vi.mocked(getHostList).mockResolvedValue({ code: 200, data: hosts } as never);
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: clusters } as never);
  return render(
    <MemoryRouter initialEntries={['/terminal']}>
      <MultiHostWorkspace mode="terminal" />
      <Location />
    </MemoryRouter>,
  );
}

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  };
});

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
  window.sessionStorage.clear();
});

describe('multi-host workspace', () => {
  it('shows PTY loss before the next inventory refresh', async () => {
    renderWorkspace([host(1)]);
    fireEvent.click(await screen.findByTestId('host-workspace-chip-agent-1'));
    fireEvent.click(await screen.findByTestId('terminal-instance-agent-1'));
    expect(screen.getByTestId('host-workspace-card-agent-1').textContent).toContain('terminal.disconnected');
  });

  it('aborts superseded reads and ignores late replies even when the transport resolves', async () => {
    let finish!: (result: Awaited<ReturnType<typeof getHostList>>) => void;
    vi.mocked(getHostList).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    vi.mocked(getHostList).mockResolvedValue({ code: 200, message: '', data: [host(1)] });
    vi.mocked(getClusterList).mockResolvedValue({ code: 200, message: '', data: [] });
    const view = (mode: 'files' | 'terminal') => (
      <MemoryRouter initialEntries={['/terminal?hosts=agent-1,Agent-1']}>
        <MultiHostWorkspace mode={mode} />
        <Location />
      </MemoryRouter>
    );
    const { rerender } = render(view('files'));
    rerender(view('terminal'));
    await screen.findByTestId('terminal-instance-agent-1');
    expect(vi.mocked(getHostList).mock.calls[0][0]?.aborted).toBe(true);
    await act(async () => { finish({ code: 200, message: '', data: [host(2)] }); });
    expect(screen.getByTestId('workspace-location').textContent).toBe('/terminal?hosts=agent-1');
    expect(screen.queryByTestId('host-workspace-chip-agent-2')).toBeNull();
  });

  it('keeps the existing terminal mounted on failed refresh and forgets focus when a host is removed', async () => {
    renderWorkspace([host(1), host(2)]);
    const chip = await screen.findByTestId('host-workspace-chip-agent-1');
    fireEvent.click(chip);
    const terminal = await screen.findByTestId('terminal-instance-agent-1');
    fireEvent.click(chip);
    expect(screen.getByTestId('host-workspace-card-agent-1').getAttribute('data-focused')).toBe('true');
    vi.mocked(getHostList).mockRejectedValueOnce(new Error());
    fireEvent.click(screen.getByText('common.refresh'));
    const retry = await screen.findByText('common.retry');
    expect(screen.getByTestId('terminal-instance-agent-1')).toBe(terminal);
    vi.mocked(getHostList).mockResolvedValueOnce({ code: 200, message: '', data: [host(2)] });
    fireEvent.click(retry);
    await waitFor(() => expect(screen.getByTestId('workspace-location').textContent).toBe('/terminal'));
    expect(screen.queryByTestId('terminal-instance-agent-1')).toBeNull();
    expect(screen.queryByTestId('host-workspace-chip-agent-1')).toBeNull();
    const refresh = await screen.findByRole('button', { name: /common\.refresh/, busy: false });
    fireEvent.click(refresh);
    expect(getHostList).toHaveBeenCalledTimes(4);
    const returned = await screen.findByTestId('host-workspace-chip-agent-1');
    expect(screen.queryByTestId('terminal-instance-agent-1')).toBeNull();
    fireEvent.click(returned);
    expect((await screen.findByTestId('host-workspace-card-agent-1')).getAttribute('data-focused')).toBe('false');
  });

  it('opens host cards, focuses a card and syncs the open set in the URL', async () => {
    renderWorkspace([host(1), host(2)]);
    fireEvent.click(await screen.findByTestId('host-workspace-chip-agent-1'));
    await screen.findByTestId('host-workspace-card-agent-1');
    fireEvent.click(screen.getByTestId('host-workspace-chip-agent-2'));
    await screen.findByTestId('host-workspace-card-agent-2');

    await waitFor(() =>
      expect(screen.getByTestId('workspace-location').textContent).toContain(
        'hosts=agent-1%2Cagent-2',
      ),
    );

    fireEvent.click(screen.getAllByRole('button', { name: 'terminal.workspace.focus' })[0]);
    expect(screen.getByTestId('host-workspace-card-agent-1').getAttribute('data-focused')).toBe('true');

    fireEvent.click(screen.getByTestId('host-workspace-chip-agent-1'));
    expect(screen.getByTestId('host-workspace-card-agent-1').getAttribute('data-focused')).toBe('true');

    fireEvent.click(screen.getAllByRole('button', { name: 'terminal.workspace.close' })[0]);
    await waitFor(() => expect(screen.queryByTestId('host-workspace-card-agent-1')).toBeNull());
  });

  it('requires a new selection after a host replacement with the same ID', async () => {
    renderWorkspace([{ ...host(1), generation: 1 }]);
    fireEvent.click(await screen.findByTestId('host-workspace-chip-agent-1'));
    await screen.findByTestId('terminal-instance-agent-1');
    vi.mocked(getHostList).mockResolvedValueOnce({ code: 200, message: '', data: [{ ...host(1), generation: 2 }] });
    fireEvent.click(screen.getByText('common.refresh'));
    await waitFor(() => expect(screen.getByTestId('workspace-location').textContent).toBe('/terminal'));
    expect(screen.queryByTestId('terminal-instance-agent-1')).toBeNull();
    fireEvent.click(screen.getByTestId('host-workspace-chip-agent-1'));
    await screen.findByTestId('terminal-instance-agent-1');
  });

  it('filters the host rail by cluster while keeping hostname and IP search', async () => {
    vi.mocked(getClusterList).mockResolvedValue({
      code: 200,
      message: '',
      data: [{ id: 7, name: 'Production', description: '', agentCount: 1, createdBy: 1, createdAt: '' }],
    } as never);
    vi.mocked(getClusterDetail).mockResolvedValue({
      code: 200,
      message: '',
      data: { id: 7, name: 'Production', description: '', createdBy: 1, agents: [host(1)] },
    } as never);
    renderWorkspace([host(1), host(2)], [{ id: 7, name: 'Production', description: '', agentCount: 1, createdBy: 1, createdAt: '' }]);
    await screen.findByTestId('host-workspace-chip-agent-1');
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'host.filterCluster' }));
    fireEvent.click(await screen.findByText('Production', { selector: '.ant-select-item-option-content' }));
    await waitFor(() => expect(screen.queryByTestId('host-workspace-chip-agent-2')).toBeNull());
    expect(screen.getByTestId('host-workspace-chip-agent-1')).toBeTruthy();

    fireEvent.change(screen.getByLabelText('terminal.workspace.searchPlaceholder'), {
      target: { value: '10.0.0.1' },
    });
    expect(screen.getByTestId('host-workspace-chip-agent-1')).toBeTruthy();
  });

  it('caps the workspace at ten open hosts', async () => {
    const hosts = Array.from({ length: 11 }, (_, index) => host(index + 1));
    renderWorkspace(hosts);
    for (const item of hosts) {
      fireEvent.click(await screen.findByTestId(`host-workspace-chip-${item.id}`));
    }
    await waitFor(() =>
      expect(document.querySelectorAll('.host-workspace-card')).toHaveLength(10),
    );
    expect(screen.queryByTestId('host-workspace-card-agent-11')).toBeNull();
  });
});
