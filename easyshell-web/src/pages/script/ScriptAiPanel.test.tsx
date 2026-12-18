import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import ScriptAiPanel from './ScriptAiPanel';
import { generateScript } from '../../api/script';
import { clearSession } from '../../api/request';
import { message } from 'antd';
vi.mock('../../api/script', () => ({ generateScript: vi.fn() }));
vi.mock('@uiw/react-codemirror', () => ({ default: ({ value }: { value: string }) => <pre>{value}</pre> }));

vi.mock('react-i18next', async (importOriginal) => ({
  ...await importOriginal<typeof import('react-i18next')>(),
  useTranslation: () => ({ t: (key: string) => key, i18n: { language: 'en-US' } }),
}));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({
    matches: false, media, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  }) });
  if (!('ResizeObserver' in window)) {
    (window as unknown as { ResizeObserver: unknown }).ResizeObserver = class {
      observe() {}
      unobserve() {}
      disconnect() {}
    };
  }
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.mocked(generateScript).mockReset();
});

const done = { type: 'DONE', result: { name: 'Preview', description: 'Changes', content: '  [ true ]\n\n', summary: '' } } as const;

function start() {
  const controller = new AbortController();
  vi.mocked(generateScript).mockReturnValueOnce(controller);
  fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Generate a script' } });
  fireEvent.click(screen.getByRole('button', { name: /script.ai.generate/ }));
  return { controller, finish: vi.mocked(generateScript).mock.calls.at(-1)![1] };
}

describe('ScriptAiPanel', () => {
  it('ignores stopped-generation callbacks after a new generation starts', () => {
    render(<ScriptAiPanel revision={0} scriptType="shell" onApply={vi.fn()} />);
    const first = start();
    fireEvent.click(screen.getByRole('button', { name: /script.ai.stop/ }));
    expect(first.controller.signal.aborted).toBe(true);
    expect(screen.getByText('script.ai.stopped')).toBeTruthy();
    start();
    act(() => first.finish(done));
    expect(screen.queryByText('Preview')).toBeNull();
    expect(screen.queryByText('script.ai.apply')).toBeNull();
    expect(screen.getByRole('button', { name: /script.ai.stop/ })).toBeTruthy();
  });
  it('cancels generation on edit and drops results on type or session change', () => {
    const props = { scriptType: 'shell', revision: 1, onApply: vi.fn() };
    const { rerender } = render(<ScriptAiPanel {...props} />);
    const first = start();
    rerender(<ScriptAiPanel {...props} revision={2} />);
    expect(first.controller.signal.aborted).toBe(true);
    act(() => first.finish(done));
    expect(screen.queryByText('Preview')).toBeNull();
    const second = start();
    act(() => second.finish(done));
    expect(screen.getByText('Preview')).toBeTruthy();
    rerender(<ScriptAiPanel {...props} revision={2} scriptType="bash" />);
    expect(screen.queryByText('Preview')).toBeNull();
    const third = start();
    act(() => third.finish(done));
    expect(screen.getByText('script.ai.apply')).toBeTruthy();
    act(() => clearSession());
    expect(screen.queryByText('script.ai.apply')).toBeNull();
    expect(screen.queryByText('Preview')).toBeNull();
  });
  it('never reports a rejected Apply as successful', () => {
    const success = vi.spyOn(message, 'success');
    const onApply = vi.fn(() => null);
    render(<ScriptAiPanel revision={5} scriptType="shell" onApply={onApply} />);
    const generation = start();
    act(() => generation.finish(done));
    fireEvent.click(screen.getByText('script.ai.apply'));
    expect(onApply).toHaveBeenCalledWith(done.result, 5);
    expect(screen.queryByText('script.ai.applied')).toBeNull();
    expect(success).not.toHaveBeenCalled();
  });
  it('shows localized failure and rate-limit feedback without an applicable draft', () => {
    const error = vi.spyOn(message, 'error').mockImplementation(vi.fn());
    render(<ScriptAiPanel revision={0} scriptType="shell" onApply={vi.fn()} />);
    const first = start();
    act(() => first.finish({ type: 'ERROR', errorCode: 'SCRIPT_GENERATION_FAILED' }));
    expect(error).toHaveBeenCalledWith('script.generationFailed');
    const second = start();
    act(() => second.finish({ type: 'RATE_LIMITED' }));
    expect(error).toHaveBeenCalledWith('script.ai.rateLimited');
    expect(screen.queryByText('script.ai.apply')).toBeNull();
  });
  it.each([undefined, 'echo existing script'])('shows the warning before generating with script %s', (currentScript) => {
    render(<ScriptAiPanel revision={0} scriptType="shell" currentScript={currentScript} onApply={vi.fn()} />);
    const warning = screen.getByRole('alert');
    expect(warning.textContent).toContain('script.ai.externalDataWarningTitle');
    expect(warning.textContent).toContain('script.ai.externalDataWarningDescription');
    expect(screen.getByRole('button', { name: /script.ai.generate/ })).toBeTruthy();
  });
});
