import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import CommandResult from './CommandResult';
import type { HostBootstrapSession } from '../../../types';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }) };
});

const session: HostBootstrapSession = {
  id: 'session-1',
  agentId: 'ag_new',
  mode: 'bound',
  operation: 'INSTALL',
  status: 'WAITING',
  command: 'curl -fsSL https://shell.example.com/install.sh | sudo bash',
  expiresAt: '2026-11-27T22:00:00Z',
  serverUrl: 'http://shell.example.com',
  hostname: 'edge-1',
  warnings: [
    'HTTP_TRANSPORT_INSECURE: the Agent connection is not encrypted; use HTTPS where possible',
    'BOUND_HTTP_INSECURE: identity pinning remains active but traffic and first bind can be intercepted',
  ],
};

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => cleanup());

describe('lifecycle command result', () => {
  it('translates transport warnings and drops the redundant HTTP line for bound mode', () => {
    render(<CommandResult session={session} />);
    expect(screen.getByText(/HTTP does not encrypt transport/)).toBeTruthy();
    expect(screen.queryByText(/the Agent connection is not encrypted/)).toBeNull();
    expect(screen.queryByText(/HTTP_TRANSPORT_INSECURE/)).toBeNull();
  });

  it('can hide warnings already shown by the enclosing dialog', () => {
    render(<CommandResult session={session} showWarnings={false} />);
    expect(screen.queryByText('Warnings')).toBeNull();
    expect(screen.queryByText(/HTTP does not encrypt transport/)).toBeNull();
  });
});
