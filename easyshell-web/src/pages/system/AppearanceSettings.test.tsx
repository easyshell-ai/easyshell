import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ThemeProvider } from '../../contexts/ThemeContext';
import AppearanceSettings from './AppearanceSettings';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options), i18n: { language: 'en-US', resolvedLanguage: 'en-US' } }) };
});
beforeEach(() => localStorage.clear());
afterEach(cleanup);

describe('appearance preferences', () => {
  it('keeps a palette through mode and accent changes, then restores the complete default', () => {
    const view = render(<ThemeProvider><AppearanceSettings /></ThemeProvider>);
    const button = (name: string) => screen.getByRole('button', { name });
    expect(button('OpenCode').getAttribute('aria-pressed')).toBe('true');
    fireEvent.click(button('VS Code'));
    expect(localStorage.getItem('easyshell-accent-color')).toBe('#007acc');
    fireEvent.click(button('Dark'));
    fireEvent.click(button('IntelliJ IDEA'));
    expect(localStorage.getItem('easyshell-accent-color')).toBe('#3574f0');
    expect(document.documentElement.dataset.theme).toBe('dark');
    fireEvent.click(button('Teal'));
    view.unmount();
    render(<ThemeProvider><AppearanceSettings /></ThemeProvider>);
    expect(button('IntelliJ IDEA').getAttribute('aria-pressed')).toBe('true');
    expect(button('Teal').getAttribute('aria-pressed')).toBe('true');
    fireEvent.click(button('Reset theme to default'));
    expect(button('OpenCode').getAttribute('aria-pressed')).toBe('true');
    expect(button('Light').getAttribute('aria-pressed')).toBe('true');
    expect(button('Coral').getAttribute('aria-pressed')).toBe('true');
  });
  it('previews and immediately saves modes, presets and custom colors, keeping invalid drafts local', () => {
    const view = render(<ThemeProvider><AppearanceSettings /></ThemeProvider>);
    fireEvent.click(screen.getByRole('button', { name: 'Dark' }));
    expect(localStorage.getItem('easyshell-theme-mode')).toBe('dark');
    expect(document.documentElement.dataset.theme).toBe('dark');
    fireEvent.click(screen.getByRole('button', { name: 'Follow system' }));
    expect(localStorage.getItem('easyshell-theme-mode')).toBe('system');
    fireEvent.click(screen.getByRole('button', { name: 'Blue' }));
    expect(screen.getByRole('button', { name: 'Blue' }).getAttribute('aria-pressed')).toBe('true');
    expect(localStorage.getItem('easyshell-accent-color')).toBe('#2563eb');
    const custom = screen.getByLabelText('Custom color', { exact: true });
    fireEvent.change(custom, { target: { value: '#abc' } });
    expect(localStorage.getItem('easyshell-accent-color')).toBe('#aabbcc');
    fireEvent.change(custom, { target: { value: 'url(https://example.com)' } });
    expect(custom.getAttribute('aria-invalid')).toBe('true');
    expect(localStorage.getItem('easyshell-accent-color')).toBe('#aabbcc');
    fireEvent.change(screen.getByLabelText('Pick a custom color'), { target: { value: '#0f766e' } });
    expect(localStorage.getItem('easyshell-accent-color')).toBe('#0f766e');
    expect(screen.getByLabelText('Custom color', { exact: true }).getAttribute('value')).toBe('#0f766e');
    view.unmount();
    render(<ThemeProvider><AppearanceSettings /></ThemeProvider>);
    expect(screen.getByRole('button', { name: 'Teal' }).getAttribute('aria-pressed')).toBe('true');
  });
});
