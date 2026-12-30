import { useState } from 'react';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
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
  it('tabs past a highlighted model into one roving effort group and restores combobox focus', async () => {
    const onChange = vi.fn();
    function Picker() {
      const [effort, setEffort] = useState<WorkspaceModelSelectProps['reasoningEffort']>('medium');
      return <WorkspaceModelSelect {...props} onChange={onChange} reasoningEffort={effort}
        onReasoningEffortChange={setEffort} />;
    }
    render(<Picker />);
    const combo = screen.getByRole('combobox');
    fireEvent.mouseDown(combo);
    const radios = await screen.findAllByRole('radio');
    const key = (key: string, which: number, shiftKey = false) =>
      fireEvent.keyDown(document.activeElement!, { key, which, keyCode: which, shiftKey });
    combo.focus();
    key('ArrowDown', 40);
    key('Tab', 9);
    const checked = (index: number) => {
      expect(document.activeElement).toBe(radios[index]);
      expect(radios.filter(radio => radio.tabIndex === 0)).toEqual([radios[index]]);
      expect(screen.getByRole('radio', { checked: true })).toBe(radios[index]);
      expect(combo.getAttribute('aria-expanded')).toBe('true');
      expect(onChange).not.toHaveBeenCalled();
    };
    checked(2);
    key('ArrowRight', 39);
    checked(3);
    key('ArrowDown', 40);
    checked(0);
    key('ArrowLeft', 37);
    checked(3);
    key('ArrowUp', 38);
    checked(2);
    key('Home', 36);
    checked(0);
    key('End', 35);
    checked(3);
    key('Tab', 9, true);
    expect(document.activeElement).toBe(combo);
    key('Tab', 9);
    checked(3);
    key('Escape', 27);
    expect(document.activeElement).toBe(combo);
    await waitFor(() => expect(combo.getAttribute('aria-expanded')).toBe('false'));
    expect(onChange).not.toHaveBeenCalled();
  });

  it('leaves forward Tab available to move past the trigger and Enter available to select models', async () => {
    const onChange = vi.fn();
    const onEffort = vi.fn();
    render(<WorkspaceModelSelect {...props} onChange={onChange} onReasoningEffortChange={onEffort} />);
    const combo = screen.getByRole('combobox');
    fireEvent.mouseDown(combo);
    const selected = await screen.findByRole('radio', { checked: true });
    fireEvent.keyDown(combo, { key: 'Tab', which: 9 });
    expect(document.activeElement).toBe(selected);
    expect(fireEvent.keyDown(selected, { key: 'Tab', which: 9 })).toBe(true);
    expect(combo.getAttribute('aria-expanded')).toBe('false');
    expect(onChange).not.toHaveBeenCalled();
    fireEvent.keyDown(combo, { key: 'Enter', which: 13, keyCode: 13 });
    fireEvent.keyUp(combo, { key: 'Enter', which: 13, keyCode: 13 });
    await waitFor(() => expect(combo.getAttribute('aria-expanded')).toBe('true'));
    fireEvent.keyDown(combo, { key: 'ArrowDown', which: 40, keyCode: 40 });
    fireEvent.keyDown(combo, { key: 'Enter', which: 13, keyCode: 13 });
    expect(onChange).toHaveBeenCalledExactlyOnceWith('private-gateway', 'internal/v2');
    expect(onEffort).not.toHaveBeenCalled();
  });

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
