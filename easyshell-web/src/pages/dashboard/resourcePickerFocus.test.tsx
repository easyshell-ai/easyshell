import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import { ConfigProvider } from 'antd';
import Dashboard from './index';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../api/host', () => ({
  getHostList: vi.fn(async () => ({ code: 200, data: [{ id: 'h1', hostname: 'Host one', status: 1 }] })),
  getDashboardStats: vi.fn(async () => ({ code: 200, data: { tasksAvailable: false } })),
}));
vi.mock('../../api/cluster', () => ({
  getClusterList: vi.fn(async () => ({ code: 200, data: [{ id: 1, name: 'Cluster one' }] })),
  getClusterDetail: vi.fn(async () => ({ code: 200, data: { id: 1, agents: [{ id: 'h1' }] } })),
}));
vi.mock('../../api/hostGeo', () => ({ getHostGeo: vi.fn(async () => ({ code: 503, data: null })) }));
vi.mock('../../api/resourceAgent', () => ({
  resolveResourceAgent: vi.fn(async ({ resourceType, resourceId }) => ({ code: 200, data: {
    id: 'r1', resourceType, resourceId, displayName: 'Resource',
    qualification: { historyReadable: true, conversationAvailable: false, executionAvailable: false },
  } })),
  getResourceChatSessions: vi.fn(async () => ({ code: 200, data: [] })),
}));
beforeEach(() => { window.localStorage.setItem('easyshell.studio.view.version', 'charts-default-v2');
  window.localStorage.setItem('easyshell.studio.view', 'scene'); });
afterEach(cleanup);

describe('office resource details keyboard focus', () => {
  it.each(['host', 'cluster'])('restores focus to the office %s trigger after Escape and close completion', async kind => {
    render(<MemoryRouter><ConfigProvider theme={{ token: { motion: false } }}><Dashboard /></ConfigProvider></MemoryRouter>);
    await screen.findByTestId('office-host-h1');
    const trigger = kind === 'host' ? screen.getByTestId('office-host-h1') : screen.getByRole('button', { name: 'Cluster one · office.zoneDetails' });
    trigger.focus();
    fireEvent.click(trigger);
    const chat = await screen.findByRole('button', { name: /office.analyzeResource/ });
    chat.focus();
    const dialog = screen.getByRole('dialog');
    expect(screen.getAllByRole('dialog')).toHaveLength(1);
    await waitFor(() => expect(dialog.contains(document.activeElement)).toBe(true));
    fireEvent.keyDown(document.activeElement!, { key: 'Escape', keyCode: 27 });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    await waitFor(() => expect(document.activeElement).toBe(trigger));
  });
});
