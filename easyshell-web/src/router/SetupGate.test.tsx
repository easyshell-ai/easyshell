import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import SetupGate from './SetupGate';
import { getSetupStatus } from '../api/setup';

vi.mock('../api/setup', () => ({ getSetupStatus: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(() => { cleanup(); vi.useRealTimers(); vi.resetAllMocks(); });
function show(path = '/login') {
  return render(<MemoryRouter initialEntries={[path]}><Routes><Route element={<SetupGate />}>
    <Route path="/login" element={<div>Login page</div>} />
    <Route path="/setup" element={<div>Setup page</div>} />
    <Route path="/task" element={<div>Task page</div>} />
  </Route></Routes></MemoryRouter>);
}
describe('initial setup routing', () => {
  it('redirects an uninitialized deployment from business routes to setup', async () => {
    vi.mocked(getSetupStatus).mockResolvedValue({ code: 200, data: { initialized: false } } as never);
    show('/task');
    expect(await screen.findByText('Setup page')).toBeTruthy();
    expect(screen.queryByText('Task page')).toBeNull();
  });
  it('closes setup after initialization', async () => {
    vi.mocked(getSetupStatus).mockResolvedValue({ code: 200, data: { initialized: true } } as never);
    show('/setup');
    expect(await screen.findByText('Login page')).toBeTruthy();
    expect(screen.queryByText('Setup page')).toBeNull();
  });
  it('waits through gateway errors and startup responses without losing the requested route', async () => {
    vi.useFakeTimers();
    vi.mocked(getSetupStatus)
      .mockRejectedValueOnce({ isAxiosError: true, response: { status: 502 } })
      .mockResolvedValueOnce({ code: 503, data: null } as never)
      .mockRejectedValueOnce({ isAxiosError: true, response: { status: 504 } })
      .mockResolvedValueOnce({ code: 200, data: { initialized: true } } as never);
    show('/task');
    await act(async () => {});
    expect(screen.getByRole('status').textContent).toContain('setup.startingTitle');
    expect(screen.queryByText('Task page')).toBeNull();
    expect(screen.queryByText('common.retry')).toBeNull();
    await act(async () => { await vi.advanceTimersByTimeAsync(6000); });
    expect(screen.getByText('setup.startingDescription')).toBeTruthy();
    await act(async () => { await vi.advanceTimersByTimeAsync(3000); });
    expect(screen.getByText('Task page')).toBeTruthy();
    expect(screen.queryByText('setup.startingTitle')).toBeNull();
  });
  it('opens first-time setup only when the status confirms it is needed', async () => {
    vi.useFakeTimers();
    vi.mocked(getSetupStatus)
      .mockRejectedValueOnce({ isAxiosError: true, code: 'ECONNABORTED' })
      .mockResolvedValue({ code: 200, data: { initialized: false } } as never);
    show();
    await act(async () => {});
    expect(screen.getByText('setup.startingTitle')).toBeTruthy();
    expect(screen.queryByText('Setup page')).toBeNull();
    await act(async () => { await vi.advanceTimersByTimeAsync(3000); });
    expect(screen.getByText('Setup page')).toBeTruthy();
  });
  it('stops automatic checks after the startup deadline and allows a fresh check', async () => {
    vi.useFakeTimers();
    const status = vi.mocked(getSetupStatus).mockResolvedValue({ code: 503, data: null } as never);
    show();
    await act(async () => { await vi.advanceTimersByTimeAsync(300_000); });
    expect(screen.getByRole('alert').textContent).toContain('setup.startingTimeout');
    const calls = status.mock.calls.length;
    await act(async () => { await vi.advanceTimersByTimeAsync(30_000); });
    expect(status).toHaveBeenCalledTimes(calls);
    status.mockResolvedValue({ code: 200, data: { initialized: true } } as never);
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'common.retry' })); });
    expect(screen.getByText('Login page')).toBeTruthy();
  });
  it('cancels a pending retry on unmount', async () => {
    vi.useFakeTimers();
    const status = vi.mocked(getSetupStatus).mockResolvedValue({ code: 503, data: null } as never);
    const view = show();
    await act(async () => {});
    const signal = status.mock.calls[0][0];
    view.unmount();
    await act(async () => { await vi.advanceTimersByTimeAsync(6000); });
    expect(signal?.aborted).toBe(true);
    expect(status).toHaveBeenCalledTimes(1);
  });
  it('preserves the connection error for browser network failures', async () => {
    vi.mocked(getSetupStatus).mockRejectedValueOnce({ isAxiosError: true, code: 'ERR_NETWORK' });
    show();
    expect((await screen.findByRole('alert')).textContent).toContain('setup.statusFailed');
    expect(screen.getByRole('button', { name: 'common.retry' })).toBeTruthy();
  });
  it.each([{ code: 500 }, { code: 200, data: {} }, { code: 200, data: { initialized: 'false' } }])('does not infer setup completion from invalid responses %#', async (response) => {
    vi.mocked(getSetupStatus).mockResolvedValueOnce(response as never).mockResolvedValue({ code: 200, data: { initialized: true } } as never);
    show();
    expect(await screen.findByText('setup.statusFailed')).toBeTruthy();
    expect(screen.queryByText('Login page')).toBeNull();
    expect(screen.queryByText('Setup page')).toBeNull();
    fireEvent.click(screen.getByText('common.retry'));
    expect(await screen.findByText('Login page')).toBeTruthy();
  });
  it('ignores responses after unmount', async () => {
    let resolve!: (response: never) => void;
    vi.mocked(getSetupStatus).mockImplementation(() => new Promise((done) => { resolve = done; }));
    const view = show(); view.unmount();
    await act(async () => resolve({ code: 200, data: { initialized: false } } as never));
    expect(screen.queryByText('Setup page')).toBeNull();
  });
});
