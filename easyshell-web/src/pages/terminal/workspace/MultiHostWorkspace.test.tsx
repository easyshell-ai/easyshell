import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import MultiHostWorkspace from './MultiHostWorkspace';
import { getHostList } from '../../../api/host';
import type { Agent } from '../../../types';

vi.mock('../../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../components/TerminalInstance', () => ({
  default: ({ agentId }: { agentId: string }) => (
    <div data-testid={`terminal-instance-${agentId}`}>terminal {agentId}</div>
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

function renderWorkspace(hosts: Agent[]) {
  vi.mocked(getHostList).mockResolvedValue({ code: 200, data: hosts } as never);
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
