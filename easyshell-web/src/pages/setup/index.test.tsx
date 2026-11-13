import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import Setup from './index';
import { completeSetup } from '../../api/setup';

const navigate = vi.hoisted(() => vi.fn());
vi.mock('react-router-dom', () => ({ useNavigate: () => navigate }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../api/setup', () => ({ completeSetup: vi.fn() }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });
function fill() {
  render(<Setup />);
  fireEvent.change(screen.getByLabelText('setup.token'), { target: { value: 'deployment-proof' } });
  fireEvent.change(screen.getByLabelText('users.field.username'), { target: { value: 'first-user' } });
  fireEvent.change(screen.getByLabelText('users.field.password'), { target: { value: 'new-password' } });
  fireEvent.change(screen.getByLabelText('setup.externalUrl'), { target: { value: 'https://easyshell.example.com' } });
  fireEvent.click(screen.getByRole('button', { name: 'setup.submit' }));
}
describe('setup completion', () => {
  it('sends the deployment proof and navigates to login only on success', async () => {
    vi.mocked(completeSetup).mockResolvedValue({ code: 200 } as never);
    fill();
    await waitFor(() => expect(navigate).toHaveBeenCalledWith('/login', { replace: true }));
    expect(completeSetup).toHaveBeenCalledWith(expect.objectContaining({ setupToken: 'deployment-proof', username: 'first-user', password: 'new-password' }));
    expect(sessionStorage.getItem('setupToken')).toBeNull();
  });
  it.each(['business', 'network'])('keeps the form available after %s failure', async (failure) => {
    if (failure === 'business') vi.mocked(completeSetup).mockResolvedValue({ code: 403, message: 'Invalid setup token' } as never);
    else vi.mocked(completeSetup).mockRejectedValue(new Error('offline'));
    fill();
    expect(await screen.findByText(failure === 'business' ? 'Invalid setup token' : 'setup.failed')).toBeTruthy();
    expect(navigate).not.toHaveBeenCalled();
    expect((screen.getByLabelText('users.field.username') as HTMLInputElement).value).toBe('first-user');
    expect((screen.getByRole('button', { name: 'setup.submit' }) as HTMLButtonElement).disabled).toBe(false);
  });
});
