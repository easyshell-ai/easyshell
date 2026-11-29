import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createInstance } from 'i18next';
import en from '../../i18n/locales/en-US.json';
import ToolHostPicker from './ToolHostPicker';
import { getHostList } from '../../api/host';

const navigate = vi.fn();
vi.mock('react-router-dom', () => ({ useNavigate: () => navigate }));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
Object.defineProperty(window, 'matchMedia', {
  writable: true,
  value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
});
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: en } } });

beforeEach(() => {
  navigate.mockReset();
  vi.mocked(getHostList).mockResolvedValue({
    code: 200,
    data: [
      { id: 'online-1', hostname: 'online.local', ip: '192.0.2.1', status: 1, os: 'linux', arch: 'amd64', cpuUsage: 20, memUsage: 30, diskUsage: 40, lastHeartbeat: '2026-11-27T10:00:00' },
      { id: 'offline-1', hostname: 'offline.local', ip: '192.0.2.2', status: 0, os: 'linux', arch: 'amd64', cpuUsage: 0, memUsage: 0, diskUsage: 0, lastHeartbeat: null },
    ],
  } as never);
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

function show(mode: 'terminal' | 'files') {
  render(<I18nextProvider i18n={i18n}><ToolHostPicker mode={mode} /></I18nextProvider>);
}

it('opens the terminal only for an online host', async () => {
  show('terminal');
  expect(await screen.findByText('online.local')).toBeTruthy();
  expect(screen.getByText('offline.local')).toBeTruthy();
  const terminalButtons = screen.getAllByRole('button', { name: en.host.terminal });
  expect(terminalButtons).toHaveLength(2);
  expect((terminalButtons[1] as HTMLButtonElement).disabled).toBe(true);

  fireEvent.click(terminalButtons[0]);
  expect(navigate).toHaveBeenCalledWith('/terminal/online-1');
});

it('uses the same picker for the file manager', async () => {
  show('files');
  expect(await screen.findByText(en.commonTools.filesDescription)).toBeTruthy();
  const fileButtons = screen.getAllByRole('button', { name: en.terminal.files.title });
  fireEvent.click(fileButtons[0]);
  expect(navigate).toHaveBeenCalledWith('/files/online-1');
});
