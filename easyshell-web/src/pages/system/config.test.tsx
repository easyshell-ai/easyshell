import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { cleanupSystemTest } from './cleanupSystemTest';
import SystemConfig from './config';
import { getSettingCatalog, getSystemConfigList, saveSystemConfig } from '../../api/system';
import type { SettingDefinitionVO, SystemConfigVO } from '../../types';

const auth = vi.hoisted(() => ({ epoch: 0, listeners: new Set<() => void>() }));
vi.mock('../../api/request', () => ({ getSessionEpoch: () => auth.epoch, subscribeSessionEpoch: (fn: () => void) => { auth.listeners.add(fn); return () => auth.listeners.delete(fn); } }));
vi.mock('../../api/system', () => ({ getSettingCatalog: vi.fn(), getSystemConfigList: vi.fn(), saveSystemConfig: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ i18n: { language: 'en' }, t: (key: string, options?: { defaultValue?: string }) => options?.defaultValue ?? key }) }));

const definition = (key: string, extra: Partial<SettingDefinitionVO> = {}): SettingDefinitionVO => ({ key, type: 'string', minimum: null, maximum: null, allowedValues: [], consumer: 'Test consumer', applicationTiming: 'NEXT_READ', secret: false, supportStatus: 'SUPPORTED', writeSurfaces: ['GENERIC'], applicability: null, ...extra });
const config = (key: string, value: string): SystemConfigVO => ({ id: 1, configKey: key, configValue: value, configGroup: 'system', description: key === 'literal.setting' ? 'Literal setting' : undefined } as SystemConfigVO);
function setup(configs: SystemConfigVO[], catalog: SettingDefinitionVO[]) {
  vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: configs } as never);
  vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: catalog } as never);
  render(<MemoryRouter><SystemConfig /></MemoryRouter>);
}
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
});
beforeEach(() => { auth.epoch++; });
afterEach(async () => { await cleanupSystemTest(); vi.resetAllMocks(); });

describe('sectioned system settings', () => {
  it('uses inline drafts, preserves literal stars, saves explicitly, and prevents concurrent writes', async () => {
    let resolve!: (value: never) => void;
    vi.mocked(saveSystemConfig).mockImplementation(() => new Promise(done => { resolve = done; }));
    setup([config('literal.setting', '***')], [definition('literal.setting')]);
    const input = await screen.findByRole('textbox', { name: 'Literal setting' });
    expect((input as HTMLInputElement).value).toBe('***');
    expect(screen.queryByRole('dialog')).toBeNull();
    fireEvent.change(input, { target: { value: '***new' } });
    expect(saveSystemConfig).not.toHaveBeenCalled();
    const button = screen.getByRole('button', { name: 'Save Literal setting' });
    fireEvent.click(button);
    fireEvent.click(button);
    expect(saveSystemConfig).toHaveBeenCalledTimes(1);
    expect(saveSystemConfig).toHaveBeenCalledWith(expect.objectContaining({ configValue: '***new' }));
    await act(async () => resolve({ code: 200 } as never));
    expect((button as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(input, { target: { value: 'second draft' } });
    expect((button as HTMLButtonElement).disabled).toBe(false);
    expect(getSystemConfigList).toHaveBeenCalledTimes(1);
  });

  it('retains a failed draft and permits an explicit retry', async () => {
    vi.mocked(saveSystemConfig).mockRejectedValueOnce(new Error('offline')).mockResolvedValue({ code: 200 } as never);
    setup([config('literal.setting', 'old')], [definition('literal.setting')]);
    const input = await screen.findByRole('textbox', { name: 'Literal setting' });
    fireEvent.change(input, { target: { value: 'draft' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save Literal setting' }));
    await screen.findByText('Could not save. Your draft is retained.');
    expect((input as HTMLInputElement).value).toBe('draft');
    fireEvent.click(screen.getByRole('button', { name: 'Save Literal setting' }));
    await waitFor(() => expect(saveSystemConfig).toHaveBeenCalledTimes(2));
    await screen.findByText('Saved');
  });

  it('uses typed controls and rejects fractional integers and empty numeric drafts', async () => {
    setup([config('ai.enabled', 'true'), config('ai.plan.failure-strategy', 'abort'), config('agent.heartbeat.interval', '30')],
      [definition('ai.enabled', { type: 'boolean' }), definition('ai.plan.failure-strategy', { type: 'enum', allowedValues: ['abort', 'skip'] }), definition('agent.heartbeat.interval', { type: 'integer', minimum: 1, maximum: 3600 })]);
    expect(await screen.findByRole('switch', { name: 'Enable AI' })).toBeTruthy();
    expect(screen.getByRole('combobox', { name: 'plan · failure strategy' })).toBeTruthy();
    const input = screen.getByRole('spinbutton', { name: 'Host heartbeat interval' });
    fireEvent.change(input, { target: { value: '1.5' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save Host heartbeat interval' }));
    await screen.findByText('Enter a value within the supported constraints.');
    expect(saveSystemConfig).not.toHaveBeenCalled();
    fireEvent.change(input, { target: { value: '' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save Host heartbeat interval' }));
    expect(saveSystemConfig).not.toHaveBeenCalled();
    fireEvent.change(input, { target: { value: '3601' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save Host heartbeat interval' }));
    expect(saveSystemConfig).not.toHaveBeenCalled();
  });

  it('keeps secrets on dedicated pages, unknown keys uneditable, and legacy limits hidden', async () => {
    setup([config('api.token', 'RAW_SECRET_CANARY'), config('unknown.key', 'unknown'), config('ai.orchestrator.max-iterations', '10'), config('ai.memory.token-budget-ratio', '0.3')],
      [definition('api.token', { type: 'secret', secret: true, writeSurfaces: ['AI_CONFIG'] }), definition('ai.orchestrator.max-iterations', { type: 'integer' })]);
    expect(await screen.findByRole('link', { name: 'Open dedicated settings' })).toBeTruthy();
    expect(screen.queryByDisplayValue('RAW_SECRET_CANARY')).toBeNull();
    expect(screen.queryByText('RAW_SECRET_CANARY')).toBeNull();
    expect(screen.queryByRole('textbox')).toBeNull();
    expect(screen.queryByText('ai.orchestrator.max-iterations')).toBeNull();
    expect(screen.queryByText('ai.memory.token-budget-ratio')).toBeNull();
  });

  it.each(['missing', 'excluded'])('fails closed for %s applicability models and unsupported settings', async model => {
    setup([config('ai.example.temperature', '0.5'), ...(model === 'excluded' ? [config('ai.example.model', 'REASONING-1')] : []), config('task.default.timeout', '600')],
      [definition('ai.example.temperature', { type: 'number', applicability: { modelKey: 'ai.example.model', excludedModels: [], excludedModelPrefixes: ['reasoning-'], whenExcluded: 'OMITTED' } }), definition('task.default.timeout', { supportStatus: 'UNSUPPORTED', type: 'integer' })]);
    expect((await screen.findByRole('spinbutton', { name: 'example · temperature' }) as HTMLInputElement).disabled).toBe(true);
    expect((screen.getByRole('spinbutton', { name: 'default · timeout' }) as HTMLInputElement).disabled).toBe(true);
  });

  it('disables editing when the catalog fails and recovers through retry', async () => {
    vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: [config('literal.setting', 'old')] } as never);
    vi.mocked(getSettingCatalog).mockRejectedValueOnce(new Error('offline')).mockResolvedValue({ code: 200, data: [definition('literal.setting')] } as never);
    render(<MemoryRouter><SystemConfig /></MemoryRouter>);
    await screen.findByText('Could not load the settings catalog. Editing is disabled.');
    expect(screen.queryByRole('textbox')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    expect(await screen.findByRole('textbox', { name: 'Literal setting' })).toBeTruthy();
  });

  it('clears drafts and ignores stale saves across authentication epochs', async () => {
    let finishSave!: (value: never) => void;
    vi.mocked(saveSystemConfig).mockImplementation(() => new Promise(done => { finishSave = done; }));
    setup([config('literal.setting', 'old account')], [definition('literal.setting')]);
    const input = await screen.findByRole('textbox', { name: 'Literal setting' });
    fireEvent.change(input, { target: { value: 'private draft' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save Literal setting' }));
    vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: [config('literal.setting', 'new account')] } as never);
    act(() => { auth.epoch++; auth.listeners.forEach(fn => fn()); });
    const fresh = await screen.findByRole('textbox', { name: 'Literal setting' });
    expect((fresh as HTMLInputElement).value).toBe('new account');
    await act(async () => finishSave({ code: 200 } as never));
    expect((fresh as HTMLInputElement).value).toBe('new account');
    expect(screen.queryByText('Saved')).toBeNull();
  });

  it('ignores an old catalog response arriving after the new account loads', async () => {
    let finishOld!: (value: never) => void;
    vi.mocked(getSystemConfigList).mockImplementationOnce(() => new Promise(done => { finishOld = done; }))
      .mockResolvedValue({ code: 200, data: [config('literal.setting', 'new account')] } as never);
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [definition('literal.setting')] } as never);
    render(<MemoryRouter><SystemConfig /></MemoryRouter>);
    act(() => { auth.epoch++; auth.listeners.forEach(fn => fn()); });
    const input = await screen.findByRole('textbox', { name: 'Literal setting' });
    await act(async () => finishOld({ code: 200, data: [config('literal.setting', 'old account')] } as never));
    expect((input as HTMLInputElement).value).toBe('new account');
    expect(screen.queryByDisplayValue('old account')).toBeNull();
  });
});
