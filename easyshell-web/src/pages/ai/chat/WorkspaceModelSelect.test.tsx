import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import en from '../../../i18n/locales/en-US.json';
import zh from '../../../i18n/locales/zh-CN.json';
import WorkspaceModelSelect from './WorkspaceModelSelect';
import type { WorkspaceModelSelectProps } from './WorkspaceModelSelect';

vi.mock('react-i18next', () => ({ useTranslation: () => ({
  t: (key: string) => en.workspaceModels[key.split('.')[1] as keyof typeof en.workspaceModels] || key,
}) }));
beforeEach(() => vi.stubGlobal('ResizeObserver', class {
  observe() {}
  unobserve() {}
  disconnect() {}
}));
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
const props: WorkspaceModelSelectProps = {
  provider: '', model: '', onChange: vi.fn(), status: 'ready', configurationUnavailable: false, failedProviders: [],
  groups: [{ provider: 'private-gateway', models: [{ provider: 'private-gateway', model: 'internal/v2', label: 'Internal model' }] }],
};

describe('workspace model selector', () => {
  it('selects the actual default row and shows the model name, with the agent taking priority', async () => {
    const systemDefault = { provider: 'private-gateway', model: 'internal/v2', automatic: true };
    const onChange = vi.fn();
    const { rerender } = render(<WorkspaceModelSelect {...props} systemDefault={systemDefault} onChange={onChange} />);
    expect(screen.getByText('Internal model').title).toBe('Automatic · Internal model · private-gateway');
    expect(onChange).not.toHaveBeenCalled();
    fireEvent.mouseDown(screen.getByRole('combobox'));
    const selected = await screen.findByRole('option', { selected: true, name: 'Internal model' });
    fireEvent.click(selected);
    expect(onChange).toHaveBeenCalledWith('private-gateway', 'internal/v2');
    rerender(<WorkspaceModelSelect {...props} mobile systemDefault={systemDefault}
      agentBinding={{ provider: 'agent-gateway', model: 'pinned' }} />);
    expect(screen.getByText('pinned')).toBeTruthy();
  });

  it('searches provider and model ID, then sends the exact pair from the connection', async () => {
    const onChange = vi.fn();
    render(<WorkspaceModelSelect {...props} onChange={onChange} />);
    fireEvent.mouseDown(screen.getByRole('combobox'));
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'private-gateway' } });
    expect(await screen.findByText('Internal model')).toBeTruthy();
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'internal/v2' } });
    fireEvent.click(await screen.findByText('Internal model'));
    expect(onChange).toHaveBeenCalledWith('private-gateway', 'internal/v2');
  });

  it('shows actual discovery errors and exposes retry without fabricating options', () => {
    const reload = vi.fn();
    render(<WorkspaceModelSelect {...props} groups={[]} status="error" reload={reload} />);
    expect(screen.getByRole('status').textContent).toBe(en.workspaceModels.error);
    expect(screen.getByText(en.workspaceModels.inherit)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: en.workspaceModels.retry }));
    expect(reload).toHaveBeenCalledOnce();
  });

  it('keeps an unavailable historical selection visible and allows explicit default inheritance', async () => {
    const onChange = vi.fn();
    render(<WorkspaceModelSelect {...props} provider="removed" model="old" onChange={onChange} />);
    expect(screen.getByText(en.workspaceModels.previousSelection)).toBeTruthy();
    fireEvent.mouseDown(screen.getByRole('combobox'));
    fireEvent.click(await screen.findByText(en.workspaceModels.inherit));
    expect(onChange).toHaveBeenCalledWith('', '');
  });

  it('provides matching Chinese and English fallback messages', () => {
    expect(Object.keys(zh.workspaceModels).sort()).toEqual(Object.keys(en.workspaceModels).sort());
    for (const value of Object.values(zh.workspaceModels)) expect(value.trim()).not.toBe('');
    for (const value of Object.values(en.workspaceModels)) expect(value.trim()).not.toBe('');
  });
});
