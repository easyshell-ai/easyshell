import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message } from 'antd';
import SystemConfig from './config';
import { getSystemConfigList, saveSystemConfig } from '../../api/system';

vi.mock('../../api/system', () => ({ getSystemConfigList: vi.fn(), saveSystemConfig: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../hooks/useResponsive', () => ({ useResponsive: () => ({ isMobile: false }) }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
});
afterEach(async () => {
  cleanup();
  await act(async () => message.destroy());
  vi.resetAllMocks();
});
describe('secret configuration editing', () => {
  it('clears the mask and preserves an unchanged secret until a new value is entered', async () => {
    vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: [{ id: 1, configKey: 'api.token', configValue: '***', configGroup: 'system' }] } as never);
    vi.mocked(saveSystemConfig).mockResolvedValue({ code: 200 } as never);
    render(<SystemConfig />);
    fireEvent.click(await screen.findByRole('button', { name: /common.edit/ }));
    const input = screen.getByLabelText('config.field.value') as HTMLInputElement;
    expect(input.value).toBe('');
    expect(screen.getByText('config.secretHint')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await screen.findByText('config.secretUnchanged');
    expect(saveSystemConfig).not.toHaveBeenCalled();
    fireEvent.change(input, { target: { value: 'replacement-secret' } });
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(saveSystemConfig).toHaveBeenCalledWith(expect.objectContaining({ configValue: 'replacement-secret' })));
  });
});
