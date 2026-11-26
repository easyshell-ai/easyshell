import { StrictMode } from 'react';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import { ConfigProvider } from 'antd';
import request, { setToken } from '../../api/request';
import type { ResourceAgentVO, ResourceChatSessionVO } from '../../types/resourceAgent';
import { ResourceConversationPicker } from './ResourceConversationPicker';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options), i18n: { language: 'en-US', resolvedLanguage: 'en-US' } }) };
});
const resource: ResourceAgentVO = {
  id: 'r1', resourceType: 'HOST', resourceId: 'h1', resourceGeneration: 1,
  displayName: 'Host one', templateKey: 'host-employee', qualification: {
    historyReadable: true, conversationAvailable: true, executionAvailable: false,
    resourceState: 'ACTIVE', reason: 'READ_ONLY_AVAILABLE',
  },
};
const session: ResourceChatSessionVO = {
  id: 's1', resourceAgentId: 'r1', title: 'password=supersecret', archivedAt: '2026-11-01',
  provider: null, messageCount: 2, createdAt: null, updatedAt: null,
};
const originalAdapter = request.defaults.adapter;
let calls: InternalAxiosRequestConfig[];
let handler: (config: InternalAxiosRequestConfig) => unknown | Promise<unknown>;
beforeEach(() => {
  calls = [];
  handler = config => {
    if (config.url?.endsWith('/resolve') || config.url === '/v1/ai/resource-agents/r1') return resource;
    if (config.method === 'post') return { session: { ...session, id: 'new' }, resourceAgent: resource };
    if (config.url?.endsWith('/sessions')) return [session];
    return { session, resourceAgent: resource };
  };
  request.defaults.adapter = (async config => {
    calls.push(config);
    return { status: 200, statusText: 'OK', headers: {}, config, data: { code: 200, data: await handler(config) } };
  }) satisfies AxiosAdapter;
});
afterEach(() => { cleanup(); request.defaults.adapter = originalAdapter; });
function props() { return { open: true, onClose: vi.fn(), locator: { type: 'HOST' as const, id: 'h1' }, onSelect: vi.fn() }; }
function view(properties = props(), strict = false) {
  const node = <ConfigProvider theme={{ token: { motion: false } }}><ResourceConversationPicker {...properties} /></ConfigProvider>;
  return strict ? <StrictMode>{node}</StrictMode> : node;
}
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>(done => { resolve = done; });
  return { promise, resolve };
}

describe('resource conversation picker API boundaries', () => {
  it('does no work while closed, then resolves and reads history without creating or loading a model', async () => {
    const properties = props();
    const mounted = render(view({ ...properties, open: false }));
    expect(calls).toHaveLength(0);
    mounted.rerender(view(properties));
    await screen.findByText('password=***');
    expect(calls.map(call => [call.method, call.url])).toEqual([
      ['post', '/v1/ai/resource-agents/resolve'], ['get', '/v1/ai/resource-agents/r1/sessions'],
    ]);
    expect(screen.getByText('Execution: Unavailable')).toBeTruthy();
    expect(document.body.textContent).not.toContain('supersecret');
    expect(screen.getAllByRole('dialog')).toHaveLength(1);
    fireEvent.click(screen.getByText('password=***'));
    await waitFor(() => expect(properties.onSelect).toHaveBeenCalledWith('s1', resource));
    expect(calls.at(-1)?.url).toBe('/v1/ai/chat/sessions/s1');
  });

  it('creates only after a nonempty explicit title submission, and refreshes via the identity GET', async () => {
    const properties = props();
    render(view(properties));
    await screen.findByText('password=***');
    const create = screen.getByRole('button', { name: 'Create new conversation' });
    expect((create as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(screen.getByLabelText('New conversation title'), { target: { value: '  Capacity  ' } });
    fireEvent.click(create);
    fireEvent.click(create);
    await waitFor(() => expect(properties.onSelect).toHaveBeenCalledWith('new', resource));
    const writes = calls.filter(call => call.method === 'post' && call.url?.endsWith('/sessions'));
    expect(writes).toHaveLength(1);
    expect(JSON.parse(writes[0].data)).toEqual({ title: 'Capacity' });
    fireEvent.click(screen.getByText('Refresh history and availability'));
    await waitFor(() => expect(calls.at(-1)?.url).toBe('/v1/ai/resource-agents/r1/sessions'));
    expect(calls.some(call => call.url === '/v1/ai/resource-agents/r1')).toBe(true);
  });

  it('rejects a title over 128 characters locally and allows correcting it without reopening', async () => {
    const properties = props();
    render(view(properties));
    await screen.findByText('password=***');
    const input = screen.getByLabelText('New conversation title');
    expect(input.getAttribute('maxlength')).toBe('128');
    fireEvent.change(input, { target: { value: 'a'.repeat(129) } });
    fireEvent.submit(input.closest('form')!);
    expect(await screen.findByRole('alert')).toHaveProperty('textContent', 'Use a conversation title of 128 characters or fewer.');
    expect(calls.filter(call => call.method === 'post')).toHaveLength(1);
    expect(properties.onSelect).not.toHaveBeenCalled();
    fireEvent.change(input, { target: { value: 'a'.repeat(128) } });
    expect(screen.queryByRole('alert')).toBeNull();
    fireEvent.submit(input.closest('form')!);
    await waitFor(() => expect(properties.onSelect).toHaveBeenCalledWith('new', resource));
    expect(JSON.parse(calls.at(-1)!.data).title).toHaveLength(128);
  });

  it('keeps archived history readable when conversation/execution are closed', async () => {
    const archived = { ...resource, qualification: { ...resource.qualification, resourceState: 'ARCHIVED', conversationAvailable: false, executionAvailable: false, reason: 'RESOURCE_ARCHIVED' } };
    handler = config => config.url?.endsWith('/resolve') ? archived : config.url?.endsWith('/sessions') ? [session] : { session, resourceAgent: archived };
    const properties = props();
    render(view(properties));
    await screen.findByText('password=***');
    expect(screen.getByText('Conversation: Unavailable')).toBeTruthy();
    expect((screen.getByLabelText('New conversation title') as HTMLInputElement).disabled).toBe(true);
    fireEvent.click(screen.getByText('password=***'));
    await waitFor(() => expect(properties.onSelect).toHaveBeenCalledWith('s1', archived));
  });

  it('fails closed on an undeployed controller without pretending identity/capabilities exist', async () => {
    handler = () => { throw new Error('404 private server detail'); };
    render(view());
    await screen.findByText('Could not complete the request. Close and reopen, or refresh available history.');
    expect(calls).toHaveLength(1);
    expect(screen.queryByText('Host one')).toBeNull();
    expect(document.body.textContent).not.toContain('private server detail');
  });

  it('does not list history when historyReadable is false', async () => {
    handler = () => ({ ...resource, qualification: { ...resource.qualification, historyReadable: false, conversationAvailable: false } });
    render(view());
    await screen.findByText('History is unavailable.');
    expect(calls).toHaveLength(1);
  });

  it('drops old resource resolution and uses only the latest selector, including StrictMode', async () => {
    const pending = deferred<ResourceAgentVO>();
    const newer = { ...resource, id: 'r2', resourceId: 'h2', displayName: 'Host two' };
    handler = config => config.url?.endsWith('/resolve') ? JSON.parse(config.data).resourceId === 'h1' ? pending.promise : newer : [{ ...session, id: 's2', resourceAgentId: 'r2', title: 'Second history' }];
    const properties = props();
    const mounted = render(view(properties, true));
    mounted.rerender(view({ ...properties, locator: { type: 'HOST', id: 'h2' } }, true));
    await screen.findByText('Second history');
    await act(async () => { pending.resolve(resource); });
    expect(screen.queryByText('Host one')).toBeNull();
    expect(calls.some(call => call.url === '/v1/ai/resource-agents/r1/sessions')).toBe(false);
  });

  it.each(['close', 'epoch', 'switch'] as const)('suppresses a late selection callback after %s', async mode => {
    const pending = deferred<{ session: ResourceChatSessionVO; resourceAgent: ResourceAgentVO }>();
    const properties = props();
    const mounted = render(view(properties));
    await screen.findByText('password=***');
    handler = config => config.url?.includes('/chat/sessions/') ? pending.promise : { ...resource, id: 'r2', resourceId: 'h2', qualification: { ...resource.qualification, historyReadable: false } };
    fireEvent.click(screen.getByText('password=***'));
    if (mode === 'close') mounted.rerender(view({ ...properties, open: false }));
    if (mode === 'switch') mounted.rerender(view({ ...properties, locator: { type: 'HOST', id: 'h2' } }));
    if (mode === 'epoch') act(() => setToken('test-account-token'));
    await act(async () => { pending.resolve({ session, resourceAgent: resource }); });
    expect(properties.onSelect).not.toHaveBeenCalled();
    if (mode === 'epoch') expect(screen.getByText('Your account changed. Close and reopen to continue.')).toBeTruthy();
  });

  it('rejects a detail response bound to a different identity', async () => {
    const properties = props();
    render(view(properties));
    await screen.findByText('password=***');
    handler = () => ({ session, resourceAgent: { ...resource, id: 'other' } });
    fireEvent.click(screen.getByText('password=***'));
    await screen.findByText('Could not complete the request. Close and reopen, or refresh available history.');
    expect(properties.onSelect).not.toHaveBeenCalled();
  });

  it('ignores a late history response after switching resources', async () => {
    const pending = deferred<ResourceChatSessionVO[]>();
    handler = config => config.url?.endsWith('/resolve') ? resource : pending.promise;
    const properties = props();
    const mounted = render(view(properties));
    await waitFor(() => expect(calls).toHaveLength(2));
    handler = () => ({ ...resource, id: 'r2', resourceId: 'h2', displayName: 'Host two', qualification: { ...resource.qualification, historyReadable: false } });
    mounted.rerender(view({ ...properties, locator: { type: 'HOST', id: 'h2' } }));
    await screen.findByText('Host two');
    await act(async () => { pending.resolve([session]); });
    expect(screen.queryByText('password=***')).toBeNull();
  });

  it('ignores a late creation response after close and reopen', async () => {
    const pending = deferred<{ session: ResourceChatSessionVO; resourceAgent: ResourceAgentVO }>();
    const properties = props();
    const mounted = render(view(properties));
    await screen.findByText('password=***');
    const normalHandler = handler;
    handler = config => config.method === 'post' && config.url?.endsWith('/sessions') ? pending.promise : normalHandler(config);
    fireEvent.change(screen.getByLabelText('New conversation title'), { target: { value: 'Capacity' } });
    fireEvent.click(screen.getByText('Create new conversation'));
    mounted.rerender(view({ ...properties, open: false }));
    mounted.rerender(view(properties));
    await screen.findByText('password=***');
    await act(async () => { pending.resolve({ session: { ...session, id: 'late' }, resourceAgent: resource }); });
    expect(properties.onSelect).not.toHaveBeenCalled();
    expect((screen.getByLabelText('New conversation title') as HTMLInputElement).value).toBe('');
  });

  it('provides a single responsive keyboard-dismissable dialog', async () => {
    const properties = props();
    render(view(properties));
    await screen.findByText('password=***');
    expect(screen.getAllByRole('dialog')).toHaveLength(1);
    expect(screen.getByRole('dialog').style.width).toContain('640px');
    expect(screen.getByRole('dialog').style.width).toContain('100vw');
    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape', keyCode: 27 });
    expect(properties.onClose).toHaveBeenCalledTimes(1);
  });
});
