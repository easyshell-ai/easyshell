import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useEffect } from 'react';
import MainLayout from './MainLayout';
import { getMe } from '../api/auth';
import { getLatestSystemVersion } from '../api/system';
import { useVersion } from '../hooks/useVersion';
import { useVerifiedSession } from '../contexts/verifiedSession';
import { preloadPage } from '../router/lazyPages';

const session = vi.hoisted(() => ({ epoch: 0, token: 'present' as string | null, navigate: vi.fn(), listeners: new Set<() => void>(), unmount: vi.fn() }));
const appearance = vi.hoisted(() => ({ dark: false, language: 'en-US' }));
const responsive = vi.hoisted(() => ({ mobile: false, pathname: '/', search: '' }));
vi.mock('../api/request', () => ({
  getToken: () => session.token,
  clearSession: vi.fn(),
  getSessionEpoch: () => session.epoch,
  subscribeSessionEpoch: (listener: () => void) => { session.listeners.add(listener); return () => { session.listeners.delete(listener); }; },
}));
vi.mock('../api/auth', () => ({ getMe: vi.fn() }));
vi.mock('../router/lazyPages', () => ({ preloadPage: vi.fn() }));
vi.mock('react-router-dom', () => ({
  useNavigate: () => session.navigate,
  useLocation: () => ({ pathname: responsive.pathname, search: responsive.search }),
  Link: ({ children, to }: { children: React.ReactNode; to: string }) => <a href={to}>{children}</a>,
  Outlet: () => <TestOutlet />,
}));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key, i18n: { language: appearance.language, changeLanguage: vi.fn() } }) }));
vi.mock('../contexts/themeContext', () => ({ useTheme: () => ({ isDark: appearance.dark, toggleTheme: vi.fn(), resetTheme: vi.fn() }) }));
vi.mock('../hooks/useResponsive', () => ({ useResponsive: () => ({ isMobile: responsive.mobile }) }));
vi.mock('../hooks/useVersion', () => ({ useVersion: vi.fn() }));
vi.mock('../api/system', () => ({ getLatestSystemVersion: vi.fn() }));
vi.mock('./SettingsModal', () => ({ default: ({ open }: { open: boolean }) =>
  open ? <div role="dialog" aria-label="settings dialog">settings dialog</div> : null }));

function TestOutlet() {
  const verified = useVerifiedSession();
  useEffect(() => () => session.unmount(), []);
  return <div data-user={verified?.userId}>private outlet</div>;
}

function changeSession(token: string | null = 'present') {
  session.token = token;
  session.epoch++;
  session.listeners.forEach((listener) => listener());
}

function deferred() {
  let resolve!: (value: never) => void;
  let reject!: (error: Error) => void;
  const promise = new Promise<never>((done, fail) => { resolve = done; reject = fail; });
  return { promise, resolve, reject };
}

Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn() }) });

beforeEach(() => {
  appearance.language = 'en-US';
  session.epoch = 0; session.token = 'present'; responsive.mobile = false; responsive.pathname = '/'; responsive.search = ''; vi.resetAllMocks();
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

describe('MainLayout session epoch', () => {
  it.each([false, true])('opens the dashboard in resources and can switch to chat (mobile: %s)', async mobile => {
    responsive.mobile = mobile;
    responsive.pathname = '/overview';
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    render(<MainLayout />);
    await screen.findByTestId('main-layout');
    if (mobile) fireEvent.click(screen.getByRole('button', { name: 'header.open_menu' }));
    const chat = await screen.findByRole('button', { name: 'nav.ai_chat' });
    expect(screen.getByRole('button', { name: 'nav.rail.resources' }).getAttribute('aria-pressed')).toBe('true');
    expect(screen.getByRole('button', { name: /nav.dashboard/ }).getAttribute('aria-current')).toBe('page');
    expect(screen.getByRole('button', { name: 'nav.script_library' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'nav.workflow' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'nav.group.automation' })).toBeNull();
    fireEvent.click(chat);
    expect(preloadPage).toHaveBeenCalledWith('/ai/chat');
    expect(session.navigate).toHaveBeenCalledWith('/ai/chat');
  });
  it('shows only related destinations and previews other modes in the mobile drawer without navigating', async () => {
    responsive.pathname = '/host';
    responsive.mobile = true;
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    render(<MainLayout />);
    fireEvent.click(await screen.findByRole('button', { name: 'header.open_menu' }));
    expect(await screen.findByRole('button', { name: /nav.host/ })).toBeTruthy();
    expect(screen.getByRole('button', { name: /nav.cluster/ })).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'nav.ai_ops' }));
    expect(screen.getByRole('button', { name: 'nav.rail.ops.schedules' }).title).toBe('nav.ai_scheduled');
    expect(screen.queryByRole('button', { name: /nav.host/ })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'nav.rail.review' }));
    expect(screen.getByRole('button', { name: 'nav.task_center' })).toBeTruthy();
    expect(session.navigate).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: /nav.approval_center/ }));
    expect(session.navigate).toHaveBeenCalledWith('/approvals');
    expect(screen.queryByText('nav.system_ai')).toBeNull();
  });
  it.each([
    ['/ai/ops/plans/13', 'nav.ai_ops', '/ai/ops?plansPage=2'],
    ['/ai/inspection/plans/13', 'nav.ai_ops', '/ai/ops?plansPage=2'],
    ['/host/agent-1', 'nav.host', '/host'],
  ])('sets the parent breadcrumb for %s', async (pathname, label, href) => {
    responsive.pathname = pathname;
    responsive.search = '?section=rules&plansPage=2';
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    render(<MainLayout />);
    expect((await screen.findByRole('link', { name: label })).getAttribute('href')).toBe(href);
  });
  it.each([false, true])('opens settings from the pinned rail (mobile: %s)', async mobile => {
    responsive.mobile = mobile;
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    render(<MainLayout />);
    await screen.findByTestId('main-layout');
    if (mobile) fireEvent.click(screen.getByRole('button', { name: 'header.open_menu' }));
    const settings = await screen.findByRole('button', { name: 'nav.system' });
    expect(settings.closest('.es-rail-bottom')).toBeTruthy();
    fireEvent.click(settings);
    expect(await screen.findByRole('dialog', { name: 'settings dialog' })).toBeTruthy();
  });
  it.each([false, true])('links to the upgrade guide for a newer stable release (mobile: %s)', async mobile => {
    responsive.mobile = mobile;
    if (mobile) appearance.language = 'zh-CN';
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    vi.mocked(useVersion).mockReturnValue({ version: 'v2.0.9', agentVersion: '3.0.0' });
    vi.mocked(getLatestSystemVersion).mockResolvedValue({ code: 200, message: 'ok', data: { version: '2.0.10' } });
    render(<MainLayout />);
    await screen.findByTestId('main-layout');
    if (mobile) {
      const menu = screen.getByRole('button', { name: 'header.open_menu' });
      await waitFor(() => expect(menu.getAttribute('aria-description')).toBe('header.version_update_link'));
      expect(menu.classList.contains('workspace-menu-has-update')).toBe(true);
      fireEvent.click(menu);
    }
    expect(await screen.findByText('EasyShell v2.0.9')).toBeTruthy();
    const link = await screen.findByRole('link', { name: 'header.version_update_link' });
    expect(link.getAttribute('href')).toBe(mobile
      ? 'https://docs.easyshell.ai/zh-cn/getting-started/quick-start/#%E6%9B%B4%E6%96%B0'
      : 'https://docs.easyshell.ai/getting-started/quick-start/#update');
    if (!mobile) {
      fireEvent.click(screen.getByRole('button', { name: 'header.collapse_sidebar' }));
      expect(screen.getByRole('link', { name: 'header.version_update_link' })).toBeTruthy();
    }
  });
  it.each([
    ['2.0.10+local', '2.0.10'],
    ['2.1.0-rc.1', '2.0.10'],
    ['2.0.10', '2.0.9'],
    ['2.0.9', '2.0.10-rc.1'],
    ['2.0.9', undefined],
  ])('keeps the installed version without prompting for %s / %s', async (installed, latest) => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    vi.mocked(useVersion).mockReturnValue({ version: installed, agentVersion: installed });
    if (latest) {
      vi.mocked(getLatestSystemVersion).mockResolvedValue({ code: 200, message: 'ok', data: { version: latest } });
    } else {
      vi.mocked(getLatestSystemVersion).mockRejectedValue(new Error('offline'));
    }
    await act(async () => { render(<MainLayout />); });
    expect(screen.getByText(`EasyShell v${installed}`)).toBeTruthy();
    expect(getLatestSystemVersion).toHaveBeenCalledOnce();
    expect(screen.queryByRole('link', { name: 'header.version_update_link' })).toBeNull();
  });
  it('offers the stable release to an installation on a prerelease of the same version', async () => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    vi.mocked(useVersion).mockReturnValue({ version: '2.0.6-rc.1', agentVersion: '2.0.6-rc.1' });
    vi.mocked(getLatestSystemVersion).mockResolvedValue({ code: 200, message: 'ok', data: { version: '2.0.6' } });
    render(<MainLayout />);
    expect(await screen.findByRole('link', { name: 'header.version_update_link' })).toBeTruthy();
  });
  it('uses a native collapse button and preserves its expanded state', async () => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    render(<MainLayout />);
    await screen.findByText('same-user');
    const collapse = screen.getByRole('button', { name: 'header.collapse_sidebar' });
    expect(collapse.tagName).toBe('BUTTON');
    expect(collapse.getAttribute('aria-expanded')).toBe('true');
    fireEvent.click(collapse);
    expect(screen.getByRole('button', { name: 'header.expand_sidebar' }).getAttribute('aria-expanded')).toBe('false');
  });
  it('does not remount the Outlet or reverify the session on theme/language changes', async () => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'same-user' } } as never);
    const view = render(<MainLayout />);
    await screen.findByText('same-user');
    const outlet = screen.getByText('private outlet');
    appearance.dark = true;
    appearance.language = 'zh-CN';
    view.rerender(<MainLayout />);
    expect(screen.getByText('private outlet')).toBe(outlet);
    expect(session.unmount).not.toHaveBeenCalled();
    expect(getMe).toHaveBeenCalledOnce();
    appearance.dark = false;
    appearance.language = 'en-US';
  });
  it('isolates and unmounts the old session until the new session is verified', async () => {
    const next = deferred();
    vi.mocked(getMe).mockResolvedValueOnce({ code: 200, data: { id: 1, username: 'old-user', role: 'admin' } } as never).mockReturnValueOnce(next.promise);
    render(<MainLayout />);
    expect(await screen.findByText('old-user')).toBeTruthy();
    expect(screen.getByText('private outlet').dataset.user).toBe('1');
    act(() => changeSession());
    expect(screen.queryByText('old-user')).toBeNull();
    expect(screen.queryByText('private outlet')).toBeNull();
    expect(session.unmount).toHaveBeenCalledOnce();
    expect(getMe).toHaveBeenCalledTimes(2);
    await act(async () => next.resolve({ code: 200, data: { id: 2, username: 'new-user', role: 'user' } } as never));
    expect(screen.getByText('new-user')).toBeTruthy();
    expect(screen.getByText('private outlet').dataset.user).toBe('2');
  });

  it('ignores stale responses and rejections across rapid session changes', async () => {
    const old = deferred();
    const middle = deferred();
    const current = deferred();
    vi.mocked(getMe).mockReturnValueOnce(old.promise).mockReturnValueOnce(middle.promise).mockReturnValueOnce(current.promise);
    render(<MainLayout />);
    act(() => changeSession());
    act(() => changeSession());
    await act(async () => current.resolve({ code: 200, data: { username: 'current-user', role: 'user' } } as never));
    await act(async () => { old.resolve({ code: 200, data: { username: 'old-user', role: 'admin' } } as never); middle.reject(new Error('stale')); });
    expect(screen.getByText('current-user')).toBeTruthy();
    expect(screen.queryByText('old-user')).toBeNull();
    expect(session.navigate).not.toHaveBeenCalled();
  });

  it('stays isolated when verification fails', async () => {
    vi.mocked(getMe).mockResolvedValueOnce({ code: 200, data: { username: 'old-user', role: 'admin' } } as never).mockResolvedValueOnce({ code: 403 } as never);
    render(<MainLayout />);
    await screen.findByText('old-user');
    await act(async () => changeSession());
    expect(screen.queryByText('old-user')).toBeNull();
    expect(screen.queryByText('private outlet')).toBeNull();
  });

  it('stays isolated on verification failure and allows a verified retry', async () => {
    vi.mocked(getMe).mockRejectedValueOnce(new Error('network error'))
      .mockResolvedValueOnce({ code: 200, data: { id: 3, username: 'retry-user' } } as never);
    await act(async () => { render(<MainLayout />); });
    expect(screen.queryByText('private outlet')).toBeNull();
    expect(session.navigate).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
    expect((await screen.findByText('private outlet')).dataset.user).toBe('3');
  });

  it('redirects immediately when initially missing a token', () => {
    session.token = null;
    render(<MainLayout />);
    expect(session.navigate).toHaveBeenCalledWith('/login');
    expect(getMe).not.toHaveBeenCalled();
    expect(screen.queryByText('private outlet')).toBeNull();
  });

  it('redirects without a token and unmounts the old outlet', async () => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { username: 'old-user', role: 'admin' } } as never);
    render(<MainLayout />);
    await screen.findByText('old-user');
    act(() => changeSession(null));
    expect(screen.queryByText('private outlet')).toBeNull();
    expect(session.unmount).toHaveBeenCalledOnce();
    expect(session.navigate).toHaveBeenCalledWith('/login');
    expect(getMe).toHaveBeenCalledTimes(1);
  });
});
