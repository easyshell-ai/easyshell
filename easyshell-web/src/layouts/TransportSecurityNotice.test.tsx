import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import TransportSecurityNotice from './TransportSecurityNotice';
import { getServerInfo } from '../api/system';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../api/system', () => ({ getServerInfo: vi.fn() }));
vi.mock('../utils/settingsNavigation', () => ({ requestSettings: vi.fn() }));

afterEach(() => { cleanup(); vi.resetAllMocks(); });

describe('transport security notice', () => {
  it('shows a persistent warning for an HTTP callback address and opens details', async () => {
    vi.mocked(getServerInfo).mockResolvedValue({
      code: 200,
      data: {
        configuredUrl: 'http://10.0.0.5:18880',
        effectiveUrl: 'http://10.0.0.5:18880',
        source: 'CONFIG',
        effectiveUrlSecure: false,
      },
    } as never);
    render(<TransportSecurityNotice />);
    const button = await screen.findByTestId('transport-security-warning');
    expect(button).toBeTruthy();
    fireEvent.click(button);
    await waitFor(() => expect(screen.getByText('header.tlsWarningDescriptionInsecure')).toBeTruthy());
    expect(screen.getByText('http://10.0.0.5:18880')).toBeTruthy();
  });

  it('shows a missing-address warning without a fabricated URL', async () => {
    vi.mocked(getServerInfo).mockResolvedValue({
      code: 200,
      data: { configuredUrl: null, effectiveUrl: null, source: 'NONE', effectiveUrlSecure: false },
    } as never);
    render(<TransportSecurityNotice />);
    const button = await screen.findByTestId('transport-security-warning');
    fireEvent.click(button);
    await waitFor(() => expect(screen.getByText('header.tlsWarningDescriptionMissing')).toBeTruthy());
    expect(screen.queryByText('header.tlsWarningEffectiveUrl')).toBeNull();
  });
});
