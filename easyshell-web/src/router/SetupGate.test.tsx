import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import SetupGate from './SetupGate';
import { getSetupStatus } from '../api/setup';

vi.mock('../api/setup', () => ({ getSetupStatus: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(() => { cleanup(); vi.resetAllMocks(); });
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
