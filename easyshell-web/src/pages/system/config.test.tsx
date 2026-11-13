import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { cleanupSystemTest } from './cleanupSystemTest';
import { MemoryRouter } from 'react-router-dom';
import SystemConfig from './config';
import { getSettingCatalog, getSystemConfigList, saveSystemConfig } from '../../api/system';

vi.mock('../../api/system', () => ({ getSettingCatalog: vi.fn(), getSystemConfigList: vi.fn(), saveSystemConfig: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../hooks/useResponsive', () => ({ useResponsive: () => ({ isMobile: false }) }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
});
afterEach(async () => {
  await cleanupSystemTest();
  vi.resetAllMocks();
});
describe('secret configuration editing', () => {
  it('round-trips a nonsecret literal three-star value and releases the modal lock', async () => {
    vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: [{ id: 1, configKey: 'literal.setting', configValue: '***', configGroup: 'system' }] } as never);
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [{ key: 'literal.setting', type: 'string', secret: false, supportStatus: 'SUPPORTED', writeSurfaces: ['GENERIC'], allowedValues: [], applicability: null }] } as never);
    vi.mocked(saveSystemConfig).mockResolvedValue({ code: 200 } as never);
    render(<MemoryRouter><SystemConfig /></MemoryRouter>);
    fireEvent.click(await screen.findByRole('button', { name: /common.edit/ }));
    const input = screen.getByLabelText('config.field.value') as HTMLInputElement;
    expect(input.value).toBe('***');
    expect(input.type).toBe('text');
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(saveSystemConfig).toHaveBeenCalledWith(expect.objectContaining({ configValue: '***' })));
    await waitFor(() => expect((screen.getByRole('button', { name: 'common.save' }) as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByRole('button', { name: /common.edit/ }));
    expect(await screen.findByRole('dialog')).toBeTruthy();
    expect((screen.getByRole('button', { name: 'common.save' }) as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(saveSystemConfig).toHaveBeenCalledTimes(2));
    // Wait for the second save's continuation and authoritative reload, not
    // just the API invocation, before disposing the component and its toast.
    await waitFor(() => expect(getSystemConfigList).toHaveBeenCalledTimes(3));
    await waitFor(() => expect(getSettingCatalog).toHaveBeenCalledTimes(3));
    await waitFor(() => expect(document.querySelector('.ant-table-wrapper .ant-spin-spinning')).toBeNull());
  });
  it('fails closed when applicability references an unresolved model key', async () => {
    vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: [{ id: 1, configKey: 'ai.example.temperature', configValue: '0.5', configGroup: 'ai' }] } as never);
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [{ key: 'ai.example.temperature', secret: false, supportStatus: 'SUPPORTED', writeSurfaces: ['GENERIC'], applicability: { modelKey: 'ai.example.model', excludedModels: [], excludedModelPrefixes: [], whenExcluded: 'OMITTED' } }] } as never);
    render(<MemoryRouter><SystemConfig /></MemoryRouter>);
    expect((await screen.findByRole('button', { name: /common.edit/ }) as HTMLButtonElement).disabled).toBe(true);
  });
  it('does not save a value outside authoritative numeric constraints', async () => {
    vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: [{ id: 1, configKey: 'agent.heartbeat.interval', configValue: '30', configGroup: 'agent' }] } as never);
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [{ key: 'agent.heartbeat.interval', secret: false, type: 'integer', minimum: 1, maximum: 3600, allowedValues: [], supportStatus: 'SUPPORTED', writeSurfaces: ['GENERIC'] }] } as never);
    render(<MemoryRouter><SystemConfig /></MemoryRouter>);
    fireEvent.click(await screen.findByRole('button', { name: /common.edit/ }));
    fireEvent.change(screen.getByLabelText('config.field.value'), { target: { value: '0' } });
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await screen.findByText('config.constraintFailed');
    expect(saveSystemConfig).not.toHaveBeenCalled();
  });
  it('keeps credentials out of the generic editor even when masked values are returned', async () => {
    vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: [{ id: 1, configKey: 'api.token', configValue: '***', configGroup: 'system' }] } as never);
    vi.mocked(saveSystemConfig).mockResolvedValue({ code: 200 } as never);
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [{ key: 'api.token', secret: true, supportStatus: 'SUPPORTED', writeSurfaces: ['AI_CONFIG'] }] } as never);
    render(<MemoryRouter><SystemConfig /></MemoryRouter>);
    expect((await screen.findByRole('button', { name: /common.edit/ }) as HTMLButtonElement).disabled).toBe(true);
    expect(saveSystemConfig).not.toHaveBeenCalled();
  });
});
