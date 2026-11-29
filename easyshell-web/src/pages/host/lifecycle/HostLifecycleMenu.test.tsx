import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import HostLifecycleMenu from './HostLifecycleMenu';
import type { LifecycleHost } from './actionAvailability';

vi.mock('react-router-dom', () => ({ useNavigate: () => vi.fn() }));
vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }) };
});

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => cleanup());

function host(overrides: Partial<LifecycleHost> = {}): LifecycleHost {
  return {
    agentId: 'ag_1', hostname: 'host-1', status: 1, mode: 'legacy',
    runtime: { capabilities: ['terminal', 'file'] }, capabilities: ['terminal', 'file'],
    ...overrides,
  };
}

async function openMenu() {
  fireEvent.click(screen.getByRole('button', { name: /Host actions/ }));
  await screen.findByRole('menuitem', { name: /Reinstall\/update Agent/ });
}

describe('host lifecycle menu', () => {
  it('keeps command actions available but explains missing runtime capabilities', async () => {
    render(<HostLifecycleMenu host={host()} />);
    await openMenu();
    expect(screen.getByRole('menuitem', { name: /Reinstall\/update Agent/ }).getAttribute('aria-disabled')).not.toBe('true');
    expect(screen.getByRole('menuitem', { name: /Delete host/ }).getAttribute('aria-disabled')).not.toBe('true');
    const reboot = screen.getByRole('menuitem', { name: /Reboot host/ });
    expect(reboot.getAttribute('aria-disabled')).toBe('true');
    expect(screen.getByText('Reboot host').getAttribute('title')).toContain('Upgrade the Agent to use this action');
  });

  it('disables live actions offline and states why', async () => {
    render(<HostLifecycleMenu host={host({ status: 0 })} />);
    await openMenu();
    expect(screen.getByRole('menuitem', { name: /Terminal/ }).getAttribute('aria-disabled')).toBe('true');
    expect(screen.getByText('Terminal').getAttribute('title')).toContain('host is offline');
  });
});
