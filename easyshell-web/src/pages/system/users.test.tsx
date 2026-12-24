import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import Users from './users';
import { createUser, deleteUser, getUserList, resetUserPassword, updateUser } from '../../api/system';

vi.mock('../../api/system', () => ({
  getUserList: vi.fn(),
  getUserDirectory: vi.fn(),
  createUser: vi.fn(),
  updateUser: vi.fn(),
  deleteUser: vi.fn(),
  resetUserPassword: vi.fn(),
}));
vi.mock('react-i18next', async () => {
  const bundle = (await import('../../i18n/locales/zh-CN.json')).default as Record<string, unknown>;
  const translate = (key: string, options?: Record<string, unknown>) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    if (typeof value !== 'string') return key;
    return Object.entries(options || {}).reduce((text, [name, item]) => text.replaceAll(`{{${name}}}`, String(item)), value);
  };
  return { useTranslation: () => ({ t: translate, i18n: { resolvedLanguage: 'zh-CN', language: 'zh-CN' } }) };
});
vi.mock('../../hooks/useResponsive', () => ({ useResponsive: () => ({ isMobile: false }) }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(async () => {
  cleanup();
  vi.resetAllMocks();
  vi.restoreAllMocks();
  window.localStorage.clear();
  window.sessionStorage.clear();
});

const TOKEN = 'synthetic-installation-proof';
const existing = { id: 1, username: 'Existing', email: 'existing@example.test', role: 'super_admin', status: 1, lastLoginAt: '', createdAt: '' };

function list(users: unknown[] = [existing]) {
  return { code: 200, message: '', data: users };
}

async function verify(token = TOKEN) {
  fireEvent.change(await screen.findByPlaceholderText('请输入安装凭据'), { target: { value: token } });
  fireEvent.click(screen.getByRole('button', { name: '验证并进入' }));
}

describe('account administration setup-token gate', () => {
  it('does not request users before a token is verified', () => {
    render(<Users />);
    expect(getUserList).not.toHaveBeenCalled();
    expect(screen.getByText('安装凭据')).toBeTruthy();
    expect(screen.queryByText('Existing')).toBeNull();
  });

  it('shows the 403 message and stays at the gate for an invalid token', async () => {
    vi.mocked(getUserList).mockResolvedValueOnce({ code: 403, message: 'forbidden', data: null } as never);
    render(<Users />);
    await verify('wrong-proof');
    await screen.findByText('安装凭据无效');
    expect(getUserList).toHaveBeenCalledWith('wrong-proof');
    expect(screen.queryByText('Existing')).toBeNull();
  });

  it('shows the 503 message when the deployer configured no credential', async () => {
    vi.mocked(getUserList).mockResolvedValueOnce({ code: 503, message: 'unconfigured', data: null } as never);
    render(<Users />);
    await verify();
    await screen.findByText('部署者未配置账号管理凭据');
    expect(screen.queryByText('Existing')).toBeNull();
  });

  it('locks the installation credential during verification, including repeated Enter presses', async () => {
    let finish!: (value: Awaited<ReturnType<typeof getUserList>>) => void;
    vi.mocked(getUserList).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    render(<Users />);
    const input = screen.getByPlaceholderText<HTMLInputElement>('请输入安装凭据');
    fireEvent.change(input, { target: { value: TOKEN } });
    act(() => {
      fireEvent.keyDown(input, { key: 'Enter', keyCode: 13 });
      fireEvent.keyDown(input, { key: 'Enter', keyCode: 13 });
    });
    expect(getUserList).toHaveBeenCalledTimes(1);
    expect(input.disabled).toBe(true);
    await act(async () => finish({ code: 403, data: [], message: '' }));
    expect(input.disabled).toBe(false);
    expect(input.value).toBe(TOKEN);
    expect(document.getElementById(input.getAttribute('aria-describedby')!)?.textContent).toContain('安装凭据无效');
  });

  it('loads the list after verification without persisting the token', async () => {
    vi.mocked(getUserList).mockResolvedValue(list() as never);
    render(<Users />);
    await verify();
    await screen.findByText('Existing');
    expect(getUserList).toHaveBeenCalledWith(TOKEN);
    expect(screen.queryByText('角色')).toBeNull();

    const session = Array.from({ length: window.sessionStorage.length },
      (_, index) => `${window.sessionStorage.key(index)}=${window.sessionStorage.getItem(window.sessionStorage.key(index) ?? '')}`).join('|');
    const local = Array.from({ length: window.localStorage.length },
      (_, index) => `${window.localStorage.key(index)}=${window.localStorage.getItem(window.localStorage.key(index) ?? '')}`).join('|');
    expect(session).not.toContain(TOKEN);
    expect(local).not.toContain(TOKEN);
  });

  it('sends the verified token with create, update, reset and disable requests', async () => {
    vi.mocked(getUserList).mockResolvedValue(list() as never);
    vi.mocked(createUser).mockResolvedValue({ code: 200, message: '', data: existing } as never);
    vi.mocked(updateUser).mockResolvedValue({ code: 200, message: '', data: existing } as never);
    vi.mocked(resetUserPassword).mockResolvedValue({ code: 200, message: '', data: null } as never);
    vi.mocked(deleteUser).mockResolvedValue({ code: 200, message: '', data: null } as never);
    render(<Users />);
    await verify();
    await screen.findByText('Existing');

    fireEvent.click(screen.getByRole('button', { name: /新增用户/ }));
    fireEvent.change(screen.getByRole('textbox', { name: '用户名' }), { target: { value: 'new-account' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'synthetic-password' } });
    fireEvent.click(screen.getByRole('button', { name: /创\s*建/ }));
    await waitFor(() => expect(createUser).toHaveBeenCalledWith(
      expect.objectContaining({ username: 'new-account' }), TOKEN));
    expect(vi.mocked(createUser).mock.calls[0][0]).not.toHaveProperty('role');

    fireEvent.click(screen.getAllByRole('button', { name: /编辑/ })[0]);
    await screen.findByText('编辑用户');
    const editDialog = screen.getAllByRole('dialog').at(-1)!;
    fireEvent.change(await within(editDialog).findByPlaceholderText('请输入邮箱（可选）'), { target: { value: 'changed@example.test' } });
    fireEvent.click(within(editDialog).getByRole('button', { name: /保\s*存/ }));
    await waitFor(() => expect(updateUser).toHaveBeenCalledWith(
      1, expect.objectContaining({ email: 'changed@example.test' }), TOKEN));

    fireEvent.click(screen.getAllByRole('button', { name: /重置密码/ })[0]);
    await screen.findByText('重置密码 - Existing');
    const passwordDialog = screen.getAllByRole('dialog').at(-1)!;
    fireEvent.change(await within(passwordDialog).findByPlaceholderText('请输入新密码'), { target: { value: 'new-password' } });
    fireEvent.click(within(passwordDialog).getByRole('button', { name: '重置密码' }));
    await waitFor(() => expect(resetUserPassword).toHaveBeenCalledWith(
      1, { newPassword: 'new-password' }, TOKEN));

    fireEvent.click(screen.getAllByRole('button', { name: /删除/ })[0]);
    fireEvent.click(await screen.findByRole('button', { name: /确\s*定/ }));
    await waitFor(() => expect(deleteUser).toHaveBeenCalledWith(1, TOKEN));
  });

  it('links invalid email feedback, excludes duplicate updates and keeps a failed edit retryable', async () => {
    vi.mocked(getUserList).mockResolvedValue(list() as never);
    let finish!: (value: Awaited<ReturnType<typeof updateUser>>) => void;
    vi.mocked(updateUser).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce({ code: 200, message: '', data: existing });
    render(<Users />);
    await verify();
    fireEvent.click(await screen.findByRole('button', { name: '编辑' }));
    const dialog = within(await screen.findByRole('dialog'));
    const email = dialog.getByRole<HTMLInputElement>('textbox', { name: '邮箱' });
    const save = dialog.getByRole('button', { name: /保\s*存/ });
    const cancel = dialog.getByRole<HTMLButtonElement>('button', { name: /取\s*消/ });
    fireEvent.change(email, { target: { value: 'invalid' } });
    fireEvent.click(save);
    await dialog.findByText('请输入有效的邮箱地址');
    expect(email.getAttribute('aria-invalid')).toBe('true');
    expect(updateUser).not.toHaveBeenCalled();
    fireEvent.change(email, { target: { value: 'first@example.test' } });
    act(() => { fireEvent.click(save); fireEvent.click(save); });
    await waitFor(() => expect(email.disabled).toBe(true));
    expect(cancel.disabled).toBe(true);
    fireEvent.click(cancel);
    expect(updateUser).toHaveBeenCalledTimes(1);
    await act(async () => finish({ code: 409, message: '', data: existing }));
    expect(email.disabled).toBe(false);
    expect(email.value).toBe('first@example.test');
    fireEvent.change(email, { target: { value: 'second@example.test' } });
    fireEvent.click(save);
    await waitFor(() => expect(updateUser).toHaveBeenLastCalledWith(
      existing.id, { email: 'second@example.test', status: 1 }, TOKEN));
  });

  it('allows an existing legacy address to pass through an account edit unchanged', async () => {
    const legacy = { ...existing, email: 'ops@internal' };
    vi.mocked(getUserList).mockResolvedValue(list([legacy]) as never);
    vi.mocked(updateUser).mockResolvedValue({ code: 200, message: '', data: legacy });
    render(<Users />);
    await verify();
    fireEvent.click(await screen.findByRole('button', { name: '编辑' }));
    fireEvent.click(await screen.findByRole('button', { name: /保\s*存/ }));
    await waitFor(() => expect(updateUser).toHaveBeenCalledWith(legacy.id, {
      email: legacy.email, status: legacy.status,
    }, TOKEN));
  });

  it.each([401, 403])('clears the token and returns to the gate after a %s admin response', async (code) => {
    vi.mocked(getUserList).mockResolvedValueOnce(list() as never);
    vi.mocked(createUser).mockResolvedValueOnce({ code, message: 'denied', data: null } as never);
    render(<Users />);
    await verify();
    await screen.findByText('Existing');

    fireEvent.click(screen.getByRole('button', { name: /新增用户/ }));
    fireEvent.change(screen.getByRole('textbox', { name: '用户名' }), { target: { value: 'new-account' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'synthetic-password' } });
    fireEvent.click(screen.getByRole('button', { name: /创\s*建/ }));

    await screen.findByText('安装凭据无效');
    expect(screen.getByPlaceholderText('请输入安装凭据')).toBeTruthy();
    expect(screen.queryByText('Existing')).toBeNull();
  });
});
