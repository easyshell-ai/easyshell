import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import HeaderActions from './HeaderActions';
import en from '../i18n/locales/en-US.json';
import zh from '../i18n/locales/zh-CN.json';

Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn() }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
afterEach(cleanup);
async function show(isMobile = false) {
  const i18n = createInstance();
  await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: en }, 'zh-CN': { translation: zh } }, interpolation: { escapeValue: false } });
  const actions = { onToggleTheme: vi.fn(), onResetTheme: vi.fn(), onLogout: vi.fn() };
  render(<MemoryRouter><I18nextProvider i18n={i18n}><HeaderActions username="tester" isMobile={isMobile} isDark {...actions} /></I18nextProvider></MemoryRouter>);
  return { i18n, ...actions };
}
describe('header actions', () => {
  it('uses native action buttons and safe external Help links', async () => {
    const actions = await show();
    const theme = screen.getByRole('button', { name: 'Switch to light mode' });
    expect(theme.tagName).toBe('BUTTON');
    fireEvent.click(theme);
    expect(actions.onToggleTheme).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByRole('button', { name: 'Help' }));
    const docs = await screen.findByRole('link', { name: /Documentation/ });
    expect(docs.getAttribute('href')).toBe('https://docs.easyshell.ai');
    expect(docs.getAttribute('rel')).toBe('noopener noreferrer');
    expect(docs.getAttribute('target')).toBe('_blank');
  });
  it('switches and persists language on desktop', async () => {
    const actions = await show();
    fireEvent.click(screen.getByRole('button', { name: /Language:/ }));
    fireEvent.click(await screen.findByText('简体中文 · Chinese (Simplified)'));
    expect(actions.i18n.language).toBe('zh-CN');
    expect(localStorage.getItem('locale')).toBe('zh-CN');
    expect(await screen.findByRole('button', { name: /语言:/ })).toBeTruthy();
  });
  it('keeps mobile language, reset and logout in the account menu', async () => {
    const actions = await show(true);
    expect(screen.queryByRole('button', { name: /Language:/ })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Account menu: tester' }));
    expect(await screen.findByText('Language')).toBeTruthy();
    fireEvent.click(screen.getByText('Reset theme to default'));
    expect(actions.onResetTheme).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByRole('button', { name: 'Account menu: tester' }));
    fireEvent.click(await screen.findByText('Sign Out'));
    expect(actions.onLogout).toHaveBeenCalledOnce();
  });
  it('restores trigger focus when the account menu closes with Escape', async () => {
    await show(true);
    const account = screen.getByRole('button', { name: 'Account menu: tester' });
    account.focus();
    fireEvent.click(account);
    fireEvent.keyDown(document, { key: 'Escape', keyCode: 27 });
    expect(document.activeElement).toBe(account);
  });
});
