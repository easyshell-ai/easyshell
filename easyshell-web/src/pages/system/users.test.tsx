import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { cleanupSystemTest } from './cleanupSystemTest';
import Users from './users';
import { createUser, getUserList } from '../../api/system';

vi.mock('../../api/system', () => ({ getUserList: vi.fn(), createUser: vi.fn(), updateUser: vi.fn(), deleteUser: vi.fn(), resetUserPassword: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../hooks/useResponsive', () => ({ useResponsive: () => ({ isMobile: false }) }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
});
afterEach(async () => {
  await cleanupSystemTest();
  vi.resetAllMocks();
});
describe('equal global accounts', () => {
  it('creates an account without role configuration or a role payload', async () => {
    vi.mocked(getUserList).mockResolvedValueOnce({ code: 200, data: [{ id: 1, username: 'Existing', role: 'viewer', status: 1 }] } as never)
      .mockResolvedValueOnce({ code: 200, data: [{ id: 1, username: 'Existing', status: 1 }, { id: 2, username: 'new-account', status: 1 }] } as never);
    vi.mocked(createUser).mockResolvedValue({ code: 200 } as never);
    render(<Users />);
    await screen.findByText('Existing');
    expect(screen.queryByText('users.col.role')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /users.createUser/ }));
    expect(screen.queryByLabelText('users.field.role')).toBeNull();
    fireEvent.change(screen.getByLabelText('users.field.username'), { target: { value: 'new-account' } });
    fireEvent.change(screen.getByLabelText('users.field.password'), { target: { value: 'new-password' } });
    fireEvent.click(screen.getByRole('button', { name: 'common.create' }));
    await waitFor(() => expect(createUser).toHaveBeenCalled());
    expect(vi.mocked(createUser).mock.calls[0][0]).not.toHaveProperty('role');
    // The POST call alone does not prove its continuation has finished: it
    // creates a static success message and starts a second list request.
    await screen.findByText('users.createSuccess');
    await screen.findByText('new-account');
    expect(getUserList).toHaveBeenCalledTimes(2);
  });
});
