import { afterEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import ProvisionHistory from './ProvisionHistory';
import { getProvisionAttempt, getProvisionAttempts } from '../../api/provision';
vi.mock('../../api/provision', () => ({ getProvisionAttempts: vi.fn(), getProvisionAttempt: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
afterEach(cleanup);
it('rejects a detail response with mismatched credential or attempt identity', async () => {
  vi.mocked(getProvisionAttempts).mockResolvedValue({ code: 200, data: [{ id: 'a', credentialId: 1, operation: 'INSPECT', status: 'EXISTING_INSTALLATION', actorName: 'actor', createdAt: 'now' }] } as never);
  vi.mocked(getProvisionAttempt).mockResolvedValue({ code: 200, data: { id: 'wrong', credentialId: 2, summary: 'Wrong detail', stages: [] } } as never);
  render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);
  fireEvent.click(await screen.findByRole('button', { name: /INSPECT/ }));
  await screen.findByText('host.attemptHistoryFailed');
  expect(screen.queryByText('Wrong detail')).toBeNull();
});
it('ignores a previous target history after target identity changes', async () => {
  let resolve!: (value: never) => void;
  vi.mocked(getProvisionAttempts).mockReturnValueOnce(new Promise(done => { resolve = done; })).mockResolvedValueOnce({ code: 200, data: [] } as never);
  const view = render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);
  view.rerender(<ProvisionHistory credentialId={2} onClose={vi.fn()} />);
  await waitFor(() => expect(getProvisionAttempts).toHaveBeenCalledWith(2, expect.anything()));
  await act(async () => resolve({ code: 200, data: [{ id: 'old', credentialId: 1, operation: 'Old operation' }] } as never));
  expect(screen.queryByText(/Old operation/)).toBeNull();
});
