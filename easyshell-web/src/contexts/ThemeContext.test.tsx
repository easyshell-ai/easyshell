import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useContext } from 'react';
import { ThemeProvider } from './ThemeContext';
import ThemeContext from './themeContext';

function Probe() {
  const { isDark, toggleTheme, resetTheme, themeMode, setThemeMode, accentColor, setAccentColor } = useContext(ThemeContext);
  return <><span data-testid="mode">{isDark ? 'dark' : 'light'}</span><span data-testid="preference">{themeMode}</span><span data-testid="accent">{accentColor}</span><button onClick={toggleTheme}>toggle</button><button onClick={resetTheme}>reset</button><button onClick={() => setThemeMode('system')}>system</button><button onClick={() => setAccentColor('#ABC')}>accent</button><button onClick={() => setAccentColor('red; background: url(https://example.com)')}>invalid</button></>;
}
const mount = () => render(<ThemeProvider><Probe /></ThemeProvider>);
beforeEach(() => localStorage.clear());
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals(); });

describe('theme preference', () => {
  it.each([null, 'invalid'])('defaults new/invalid preference %s to light', (saved) => {
    if (saved) localStorage.setItem('easyshell-theme-mode', saved);
    mount();
    expect(screen.getByTestId('mode').textContent).toBe('light');
    expect(localStorage.getItem('easyshell-theme-mode')).toBe('light');
    expect(document.documentElement.dataset.theme).toBe('light');
  });
  it.each(['dark', 'light'])('respects saved %s and updates document/semantics', (saved) => {
    localStorage.setItem('easyshell-theme-mode', saved);
    mount();
    expect(screen.getByTestId('mode').textContent).toBe(saved);
    expect(document.documentElement.dataset.theme).toBe(saved);
    expect(document.documentElement.style.getPropertyValue('--es-sem-risk-high-text')).not.toBe('');
  });
  it.each(['dark', 'light'])('migrates an explicit legacy %s preference', (saved) => {
    localStorage.setItem('easyshell-theme', saved);
    mount();
    expect(screen.getByTestId('mode').textContent).toBe(saved);
    expect(localStorage.getItem('easyshell-theme')).toBeNull();
  });
  it('prioritizes the modern preference, toggles, resets to light and persists across remount', () => {
    localStorage.setItem('easyshell-theme-mode', 'light');
    localStorage.setItem('easyshell-theme', 'dark');
    const view = mount();
    expect(screen.getByTestId('mode').textContent).toBe('light');
    fireEvent.click(screen.getByText('toggle'));
    expect(localStorage.getItem('easyshell-theme-mode')).toBe('dark');
    fireEvent.click(screen.getByText('reset'));
    expect(localStorage.getItem('easyshell-theme-mode')).toBe('light');
    view.unmount();
    mount();
    expect(screen.getByTestId('mode').textContent).toBe('light');
  });
  it('follows system changes, preserves system preference, and cleans up on toggle/unmount', () => {
    let listener: ((event: MediaQueryListEvent) => void) | undefined;
    const media = { matches: true, addEventListener: vi.fn((_event, callback) => { listener = callback; }), removeEventListener: vi.fn() };
    vi.stubGlobal('matchMedia', vi.fn(() => media));
    localStorage.setItem('easyshell-theme-mode', 'system');
    localStorage.setItem('easyshell-theme', 'light');
    const view = mount();
    expect(screen.getByTestId('mode').textContent).toBe('dark');
    act(() => { media.matches = false; listener!({ matches: false } as MediaQueryListEvent); });
    expect(screen.getByTestId('mode').textContent).toBe('light');
    expect(localStorage.getItem('easyshell-theme-mode')).toBe('system');
    fireEvent.click(screen.getByText('toggle'));
    expect(localStorage.getItem('easyshell-theme-mode')).toBe('dark');
    expect(media.removeEventListener).toHaveBeenCalledWith('change', listener);
    fireEvent.click(screen.getByText('system'));
    view.unmount();
    expect(media.removeEventListener).toHaveBeenCalledTimes(2);
  });
  it('normalizes, persists and restores safe accent colors and rejects injected CSS', () => {
    const view = mount();
    fireEvent.click(screen.getByText('accent'));
    expect(localStorage.getItem('easyshell-accent-color')).toBe('#aabbcc');
    fireEvent.click(screen.getByText('invalid'));
    expect(screen.getByTestId('accent').textContent).toBe('#aabbcc');
    view.unmount();
    mount();
    expect(screen.getByTestId('accent').textContent).toBe('#aabbcc');
  });
  it('falls back from unsafe stored colors and remains usable when storage is unavailable', () => {
    localStorage.setItem('easyshell-accent-color', 'var(--unsafe)');
    const view = mount();
    expect(screen.getByTestId('accent').textContent).toBe('#a9583e');
    view.unmount();
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw new Error('disabled'); });
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('disabled'); });
    mount();
    fireEvent.click(screen.getByText('toggle'));
    expect(screen.getByTestId('mode').textContent).toBe('dark');
  });
  it.each([['#0f766e', '#a9583e'], ['#2563eb', '#2563eb'], ['#abc', '#aabbcc']])(
    'migrates the previous automatic accent and preserves custom colors: %s', (oldColor, expected) => {
      localStorage.setItem('easyshell-accent-color', oldColor);
      localStorage.setItem('easyshell-theme-mode', 'system');
      mount();
      expect(screen.getByTestId('accent').textContent).toBe(expected);
      expect(screen.getByTestId('preference').textContent).toBe('system');
      expect(localStorage.getItem('easyshell-theme-preset')).toBe('opencode');
    });
  it('rejects unknown preset identifiers', () => {
    localStorage.setItem('easyshell-theme-preset', '__proto__');
    mount();
    expect(localStorage.getItem('easyshell-theme-preset')).toBe('opencode');
  });
});
