import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import ScriptAiPanel from './ScriptAiPanel';
import { generateScript } from '../../api/script';
vi.mock('../../api/script', () => ({ generateScript: vi.fn() }));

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
afterEach(cleanup);

describe('ScriptAiPanel external data warning', () => {
  it('ignores stopped-generation callbacks after a new generation starts', async () => {
    const callbacks: Parameters<typeof generateScript>[] = [];
    vi.mocked(generateScript).mockImplementation((...args) => { callbacks.push(args); return new AbortController(); });
    render(<ScriptAiPanel scriptType="shell" onApply={vi.fn()} />);
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Generate a script' } });
    fireEvent.click(screen.getByRole('button', { name: /script.ai.generate/ }));
    fireEvent.click(screen.getByRole('button', { name: /script.ai.stop/ }));
    expect(screen.getByText('script.ai.stoppedPartial')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /script.ai.generate/ }));
    await act(async () => { callbacks[0][1]({ type: 'CONTENT', content: 'old callback' } as never); callbacks[0][3](); });
    expect(screen.queryByText('old callback')).toBeNull();
    expect(screen.getByRole('button', { name: /script.ai.stop/ })).toBeTruthy();
  });
  it.each([undefined, 'echo existing script'])('shows the warning before generating with script %s', (currentScript) => {
    render(<ScriptAiPanel scriptType="shell" currentScript={currentScript} onApply={vi.fn()} />);
    const warning = screen.getByRole('alert');
    expect(warning.textContent).toContain('script.ai.externalDataWarningTitle');
    expect(warning.textContent).toContain('script.ai.externalDataWarningDescription');
    expect(screen.getByRole('button', { name: /script.ai.generate/ })).toBeTruthy();
  });
});
