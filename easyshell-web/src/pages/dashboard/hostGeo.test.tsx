import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import { ConfigProvider } from 'antd';
import Dashboard from './index';
import { getHostGeo } from '../../api/hostGeo';
import { setToken } from '../../api/request';
import type { HostGeo } from '../../types/hostGeo';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('zh-CN', key, options), i18n: { language: 'zh-CN', resolvedLanguage: 'zh-CN' } }) };
});
vi.mock('../../api/host', () => ({
  getHostList: vi.fn(async () => ({ code: 200, data: [
    { id: 'h1', hostname: 'One', ip: '10.0.0.1', reportedIp: '10.0.0.2', connectionIp: '192.0.2.1', ipSource: 'agent_report' },
    { id: 'h2', hostname: 'Two', ip: '10.0.0.3' },
  ] })),
  getDashboardStats: vi.fn(async () => ({ code: 200, data: { tasksAvailable: false } })),
}));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn(async () => ({ code: 200, data: [] })), getClusterDetail: vi.fn() }));
vi.mock('../../api/hostGeo', () => ({ getHostGeo: vi.fn() }));
const unknown: HostGeo = { agentId: 'h1', addressSource: 'agent_report', addressScope: 'public', countryCode: null, region: null, city: null, source: 'unknown', databaseVersion: null, lookedUpAt: null, unknownReason: 'NO_OFFLINE_DATABASE' };
beforeEach(() => {
  vi.clearAllMocks();
  window.localStorage.setItem('easyshell.studio.view.version', 'charts-default-v2');
  window.localStorage.setItem('easyshell.studio.view', 'scene');
  vi.mocked(getHostGeo).mockImplementation(async id => ({ code: 200, message: '', data: { ...unknown, agentId: id } }));
});
afterEach(cleanup);
function mount() { return render(<MemoryRouter><ConfigProvider theme={{ token: { motion: false } }}><Dashboard /></ConfigProvider></MemoryRouter>); }
async function open(id = 'h1') { fireEvent.click(await screen.findByTestId(`office-host-${id}`)); }

describe('office on-demand host geography', () => {
  it('does not query on render, hover or office refresh; displays stored addresses and honest unknown status on click', async () => {
    mount();
    const desk = await screen.findByTestId('office-host-h1');
    fireEvent.mouseOver(desk);
    fireEvent.click(screen.getByRole('button', { name: /刷新状态/ }));
    expect(getHostGeo).not.toHaveBeenCalled();
    fireEvent.click(desk);
    expect(await screen.findByText('未配置定位来源。')).toBeTruthy();
    expect(screen.getByText('IP 地址: 10.0.0.1')).toBeTruthy();
    expect(screen.getByText('主机上报 IP: 10.0.0.2')).toBeTruthy();
    expect(screen.getByText('连接 IP: 192.0.2.1')).toBeTruthy();
    expect(screen.getByText('IP 来源: 主机上报')).toBeTruthy();
    expect(screen.getByText('地址范围: 公网')).toBeTruthy();
    expect(screen.getByText('地区 / 国家: 未知')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /刷新状态/ }));
    await waitFor(() => expect(getHostGeo).toHaveBeenCalledTimes(1));
    expect(getHostGeo).toHaveBeenCalledWith('h1');
  });

  it('does not display country guesses from an untrusted result', async () => {
    vi.mocked(getHostGeo).mockResolvedValue({ code: 200, message: '', data: { ...unknown, countryCode: 'GUESS', region: 'Guess region', unknownReason: 'UNTRUSTED_ADDRESS' } });
    mount(); await open();
    expect(await screen.findByText('来源未核验。')).toBeTruthy();
    expect(screen.queryByText(/GUESS|Guess region/)).toBeNull();
  });

  it.each(['envelope', 'network', 'wrongHost'])('shows request unavailable for %s failures', async failure => {
    if (failure === 'network') vi.mocked(getHostGeo).mockRejectedValue(new Error('internal private error'));
    else vi.mocked(getHostGeo).mockResolvedValue({ code: failure === 'envelope' ? 404 : 200, message: '', data: { ...unknown, agentId: 'wrong' } });
    mount(); await open();
    expect(await screen.findByRole('alert')).toHaveProperty('textContent', '定位请求不可用，接口可能未部署或服务暂不可用。');
    expect(screen.queryByText('未配置定位来源。')).toBeNull();
  });

  it.each(['switch', 'close', 'epoch'])('discards a late geography response after %s', async action => {
    let resolve!: (value: { code: number; message: string; data: HostGeo }) => void;
    vi.mocked(getHostGeo).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    mount(); await open();
    await waitFor(() => expect(getHostGeo).toHaveBeenCalledTimes(1));
    if (action === 'switch') await open('h2');
    if (action === 'close') fireEvent.click(screen.getByRole('button', { name: 'Close' }));
    if (action === 'epoch') act(() => setToken('geo-test-account'));
    await act(async () => resolve({ code: 200, message: '', data: { ...unknown, source: 'offline_geoip', unknownReason: null, countryCode: 'LATE_COUNTRY' } }));
    expect(screen.queryByText(/LATE_COUNTRY/)).toBeNull();
    if (action === 'switch') expect(await screen.findByText('未配置定位来源。')).toBeTruthy();
    if (action === 'epoch') expect(screen.queryByTestId('office-host-h1')).toBeNull();
  });
});
