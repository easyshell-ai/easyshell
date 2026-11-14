import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { useContext } from 'react';
import { ThemeProvider } from './ThemeContext';
import ThemeContext from './themeContext';

function Probe() {
  const { isDark, toggleTheme, resetTheme } = useContext(ThemeContext);
  return <><span data-testid="mode">{isDark ? 'dark' : 'light'}</span><button onClick={toggleTheme}>toggle</button><button onClick={resetTheme}>reset</button></>;
}
const mount = () => render(<ThemeProvider><Probe /></ThemeProvider>);
beforeEach(() => localStorage.clear());
afterEach(cleanup);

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
});
