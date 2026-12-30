import { createRef, useState } from 'react';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ComponentRef } from 'react';
import { ConfigProvider, Input } from 'antd';
import ChatInput from './ChatInput';
import { referencePickerLabels } from './ReferencePicker';
import { getChatMcpConnections, getChatSkills } from '../../../api/extensions';
import { getKnowledgeBases } from '../../../api/customKnowledge';
import request, { getSessionEpoch } from '../../../api/request';
import { VerifiedSessionContext } from '../../../contexts/verifiedSession';
import { chatConnectorLabels } from '../../../i18n/chatConnectors';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({
  status: 'ready', failedProviders: [], configurationUnavailable: false,
  groups: [
    { provider: 'private-gateway', models: [{ provider: 'private-gateway', model: 'internal/v2', label: 'Internal model' }] },
    { provider: 'other-gateway', models: [{ provider: 'other-gateway', model: 'other/v3', label: 'Other model' }] },
  ],
}) }));
vi.mock('../../../components/conversation/AttachmentPreview', () => ({ default: () => null }));
vi.mock('../../../api/extensions', () => ({ getChatSkills: vi.fn(), getChatMcpConnections: vi.fn() }));
vi.mock('../../../api/customKnowledge', () => ({ getKnowledgeBases: vi.fn() }));
beforeEach(() => vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} }));
afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.unstubAllEnvs(); vi.restoreAllMocks(); });
const props = () => ({ provider: 'default', model: '', enableTools: true, inputValue: 'review', loading: false,
  isStreaming: false, targetTreeData: [], selectedTargetIds: [], loadingTargets: false,
  inputRef: createRef<ComponentRef<typeof Input.TextArea>>(), onProviderChange: vi.fn(), onModelChange: vi.fn(),
  onEnableToolsChange: vi.fn(), onInputChange: vi.fn(), onSelectedTargetIdsChange: vi.fn(), onSend: vi.fn(),
  onStop: vi.fn(), onKeyDown: vi.fn(), onAddAttachments: vi.fn(), onRemoveAttachment: vi.fn() });

async function openResourceSelect() {
  const select = await screen.findByRole('combobox', { name: 'workspace.composer.selectResource' });
  await waitFor(() => expect((select as HTMLInputElement).disabled).toBe(false));
  fireEvent.mouseDown(select);
}

function renderDraft(callbacks: ReturnType<typeof props>) {
  function Composer() {
    const [value, setValue] = useState(callbacks.inputValue);
    return <ChatInput {...callbacks} inputValue={value} onInputChange={next => {
      setValue(next);
      callbacks.onInputChange(next);
    }} />;
  }
  return render(<Composer />);
}

describe('one-question external source', () => {
  const labels = chatConnectorLabels('en-US');
  const source = { selection: 'docs_1:9007199254740993', name: 'Team docs', description: 'token=private-description', queryIds: ['502', 'ECONNRESET'] };
  const second = { selection: 'other:7', name: 'On call', queryIds: ['502', 'nginx'] };
  const term = (name: string) => screen.getByRole<HTMLInputElement>('checkbox', { name });
  const add = () => fireEvent.click(screen.getByRole('button', { name: 'workspace.composer.addContext' }));
  const confirm = () => screen.getByRole<HTMLButtonElement>('button', { name: 'common.confirm' });

  function controlledSource() {
    const callbacks = { ...props(), onConnectorChange: vi.fn() };
    function Composer({ chatView = 1, locked = false }) {
      const [connectorId, setId] = useState<string>();
      const [connectorQueryIds, setQueryIds] = useState<readonly string[]>();
      const [value, setValue] = useState('Where is password=private-question?');
      return <ChatInput {...callbacks} inputValue={value} onInputChange={next => {
        callbacks.onInputChange(next);
        setValue(next);
      }} chatView={chatView} resourceScopeLocked={locked} connectorId={connectorId} connectorQueryIds={connectorQueryIds} onConnectorChange={(id, ids) => {
        callbacks.onConnectorChange(id, ids);
        setId(id);
        setQueryIds(ids);
      }} />;
    }
    return { callbacks, Composer };
  }

  it('uses the authenticated picker only on demand, confirms an opaque selection and never changes or submits the draft', async () => {
    const get = vi.spyOn(request, 'get').mockResolvedValue({ code: 200, data: [source, { ...second, name: 'On call token=private-name' }] });
    const { callbacks, Composer } = controlledSource();
    const view = render(<ConfigProvider theme={{ token: { motion: false } }}><Composer /></ConfigProvider>);
    const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
    add();
    const choice = await screen.findByRole('menuitem', { name: labels.useSource });
    expect(get).not.toHaveBeenCalled();
    choice.focus();
    // Consuming the opening Enter prevents native activation of the modal's Close button.
    expect(fireEvent.keyDown(choice, { key: 'Enter', keyCode: 13, which: 13 })).toBe(false);
    const select = await screen.findByRole('combobox', { name: 'workspace.composer.selectResource' });
    await waitFor(() => expect(document.activeElement).toBe(select));
    await openResourceSelect();
    expect(get).toHaveBeenCalledExactlyOnceWith('/v1/knowledge/connectors/available', { signal: expect.any(AbortSignal) });
    expect(screen.getByText(labels.sharing)).toBeTruthy();
    expect(screen.getByRole('dialog').innerHTML).not.toContain('private-question');
    expect(document.body.innerHTML).not.toMatch(/private-description|private-name|docs_1:9007199254740993/);
    expect(confirm().disabled).toBe(true);
    fireEvent.click(await screen.findByText(source.name));
    expect(confirm().disabled).toBe(true);
    fireEvent.click(term('ECONNRESET'));
    fireEvent.click(term('502'));
    expect(within(screen.getByRole('dialog')).getByText('ECONNRESET 502').textContent).toBe('ECONNRESET 502');
    expect(callbacks.onConnectorChange).not.toHaveBeenCalled();
    fireEvent.click(confirm());
    expect(callbacks.onConnectorChange).toHaveBeenCalledExactlyOnceWith(source.selection, ['ECONNRESET', '502']);
    expect(callbacks.onInputChange).not.toHaveBeenCalled();
    await waitFor(() => expect(document.activeElement).toBe(input));
    const remove = within(view.container).getByRole('button', { name: `common.remove: ${source.name}` });
    expect(remove.textContent).toBe(source.name);
    expect(input.value).toBe('Where is password=private-question?');
    expect(within(view.container).getByText(labels.sharing)).toBeTruthy();
    expect(within(view.container).getByText('ECONNRESET 502')).toBeTruthy();
    add();
    for (const name of ['useSkill', 'useMcp', 'useKnowledge']) {
      expect((await screen.findByRole('menuitem', { name: `workspace.composer.${name}` })).getAttribute('aria-disabled')).toBe('true');
    }
    expect(screen.getByRole('menuitem', { name: referencePickerLabels('en-US').add }).getAttribute('aria-disabled')).toBe('true');
    fireEvent.keyDown(window, { key: 'Escape', keyCode: 27 });
    fireEvent.change(input, { target: { value: '@knowledge:kb_team question' } });
    expect(within(view.container).getByText(labels.conflict)).toBeTruthy();
    fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true });
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.sendMessage' }).disabled).toBe(true);
    fireEvent.click(remove);
    expect(callbacks.onConnectorChange).toHaveBeenLastCalledWith(undefined, undefined);
    expect(document.activeElement).toBe(input);
    expect(input.value).toBe('question');
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.sendMessage' }).disabled).toBe(false);
    expect(callbacks.onSend).not.toHaveBeenCalled();
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
  });

  it.each([false, true])('returns focus to Add on Escape during a pending source request (mobile: %s)', async mobile => {
    // rc-portal keys Escape by ID. Its test mode gives the menu and modal the same ID.
    vi.stubEnv('NODE_ENV', 'development');
    if (mobile) vi.stubGlobal('innerWidth', 320);
    const get = vi.spyOn(request, 'get').mockImplementationOnce(() => new Promise(() => {}));
    const { callbacks, Composer } = controlledSource();
    render(<ConfigProvider theme={{ token: { motion: false } }}><Composer /></ConfigProvider>);
    const trigger = screen.getByRole('button', { name: 'workspace.composer.addContext' });
    trigger.focus();
    fireEvent.click(trigger);
    fireEvent.click(await screen.findByRole(mobile ? 'button' : 'menuitem', { name: labels.useSource }));
    const hint = await screen.findByText(labels.sharing);
    await waitFor(() => expect(document.activeElement).toBe(hint));
    fireEvent.keyDown(hint, { key: 'Escape', keyCode: 27, which: 27 });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(document.activeElement).toBe(trigger);
    expect(get.mock.calls[0][1]?.signal?.aborted).toBe(true);
    expect(callbacks.onConnectorChange).not.toHaveBeenCalled();
    expect(callbacks.onInputChange).not.toHaveBeenCalled();
    expect(callbacks.onSend).not.toHaveBeenCalled();
  });

  it('keeps a mobile resource-bound draft intact through switching, removal and undo', async () => {
    vi.stubGlobal('innerWidth', 375);
    vi.spyOn(request, 'get').mockResolvedValue({ code: 200, data: [source, second] });
    const { callbacks, Composer } = controlledSource();
    const view = render(<Composer locked />);
    async function choose(name: string, query: string) {
      screen.getByRole('button', { name: 'workspace.composer.addContext' }).focus();
      add();
      fireEvent.click(await screen.findByRole('button', { name: labels.useSource }));
      expect(document.activeElement).toBe(screen.getByText(labels.sharing, { selector: 'p' }));
      fireEvent.click(await screen.findByRole('button', { name }));
      expect(confirm().disabled).toBe(true);
      fireEvent.click(term(query));
      fireEvent.click(confirm());
      await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
      const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
      await waitFor(() => expect(document.activeElement).toBe(input));
    }
    await choose(source.name, '502');
    await choose(second.name, 'nginx');
    expect(callbacks.onConnectorChange).toHaveBeenLastCalledWith(second.selection, ['nginx']);
    expect(screen.getByRole('button', { name: 'common.remove: On call' })).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Undo: Team docs' }));
    expect(callbacks.onConnectorChange).toHaveBeenLastCalledWith(source.selection, ['502']);
    fireEvent.click(screen.getByRole('button', { name: 'common.remove: Team docs' }));
    expect(callbacks.onConnectorChange).toHaveBeenLastCalledWith(undefined, undefined);
    view.rerender(<Composer locked chatView={2} />);
    expect(screen.queryByRole('button', { name: /Undo/ })).toBeNull();
    expect(callbacks.onInputChange).not.toHaveBeenCalled();
    expect(callbacks.onSend).not.toHaveBeenCalled();
    expect(callbacks.onSelectedTargetIdsChange).not.toHaveBeenCalled();
  });

  it('requires a fresh choice after each source or version change and limits the ordered preview to eight distinct tokens', async () => {
    vi.stubGlobal('innerWidth', 375);
    const tokens = ['502', '503', '504', '408', 'timeout', 'tls', 'dns', 'nginx', 'redis'];
    const next = { ...source, selection: 'docs_1:9007199254740994', name: 'Updated docs', queryIds: [...tokens, '502'] };
    vi.spyOn(request, 'get').mockResolvedValue({ code: 200, data: [source, second, next] });
    const { callbacks, Composer } = controlledSource();
    render(<Composer />);
    add();
    fireEvent.click(await screen.findByRole('button', { name: labels.useSource }));
    for (const item of [source, next, second, next]) {
      fireEvent.click(await screen.findByRole('button', { name: item.name }));
      expect(confirm().disabled).toBe(true);
      expect(term('502').checked).toBe(false);
      fireEvent.click(term('502'));
    }
    for (const id of tokens.slice(1, 8)) fireEvent.click(term(id));
    expect(term('redis').disabled).toBe(true);
    fireEvent.click(term('502'));
    fireEvent.click(term('redis'));
    expect(screen.getByText(tokens.slice(1).join(' '))).toBeTruthy();
    fireEvent.click(confirm());
    expect(callbacks.onConnectorChange).toHaveBeenCalledExactlyOnceWith(next.selection, tokens.slice(1));
  });

  it('does not offer legacy sources without a usable token catalog or accept search input as a query', async () => {
    vi.stubGlobal('innerWidth', 375);
    vi.spyOn(request, 'get').mockResolvedValue({ code: 200, data: [
      { selection: 'legacy:1', name: 'Legacy' }, { ...source, queryIds: [] },
      { ...second, queryIds: [null, '', 'two words', 502] }, { ...source, selection: 'unversioned' },
    ] });
    const { callbacks, Composer } = controlledSource();
    render(<Composer />);
    add();
    fireEvent.click(await screen.findByRole('button', { name: labels.useSource }));
    expect(await screen.findByText(labels.empty)).toBeTruthy();
    expect(confirm().disabled).toBe(true);
    expect(callbacks.onConnectorChange).not.toHaveBeenCalled();
  });

  it('discards late lists on a chat switch and never renders an API error or auto-selects a source', async () => {
    vi.stubGlobal('innerWidth', 375);
    let resolve!: (result: unknown) => void;
    const get = vi.spyOn(request, 'get').mockImplementationOnce(() => new Promise(done => { resolve = done; }))
      .mockResolvedValueOnce({ code: 403, message: 'token=private-error', data: [source] })
      .mockResolvedValueOnce({ code: 200, data: [] });
    const { callbacks, Composer } = controlledSource();
    const view = render(<Composer />);
    const open = async () => {
      add();
      fireEvent.click(await screen.findByRole('button', { name: labels.useSource }));
    };
    await open();
    const signal = get.mock.calls[0][1]?.signal;
    view.rerender(<Composer chatView={2} />);
    expect(signal?.aborted).toBe(true);
    await open();
    expect(await screen.findByText('workspace.composer.loadFailed')).toBeTruthy();
    await act(async () => resolve({ code: 200, data: [source] }));
    expect(document.body.innerHTML).not.toMatch(/private-error|Team docs/);
    expect(confirm().disabled).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'common.close' }));
    await open();
    expect(await screen.findByText(labels.empty)).toBeTruthy();
    expect(confirm().disabled).toBe(true);
    expect(callbacks.onConnectorChange).not.toHaveBeenCalled();
    expect(callbacks.onSend).not.toHaveBeenCalled();
  });

  it('rejects incompatible modes, pending states and explicit directives in either order', async () => {
    vi.stubGlobal('innerWidth', 375);
    const get = vi.spyOn(request, 'get');
    const callbacks = { ...props(), onConnectorChange: vi.fn() };
    const view = render(<ChatInput {...callbacks} />);
    add();
    for (const blocked of [
      { executionMode: 'PLAN' as const }, { enableTools: false }, { connectorDisabled: true },
      { readOnly: true }, { submitting: true }, { resourceScopeLoading: true },
      { inputValue: `@skill:ext_${'a'.repeat(40)} question` },
      { inputValue: `@mcp:ext_${'a'.repeat(40)} question` },
      { inputValue: '@knowledge:kb_team question' },
      { inputValue: '@record:ops:1 question' },
      { inputValue: `@block:local:Guide:12:${'a'.repeat(64)}:3 question` },
    ]) {
      view.rerender(<ChatInput {...callbacks} {...blocked} />);
      expect((await screen.findByRole<HTMLButtonElement>('button', { name: labels.useSource })).disabled).toBe(true);
    }
    expect(get).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'common.close' }));
    for (const blocked of [
      { inputValue: '@knowledge:kb_team question' }, { isStreaming: true }, { connectorDisabled: true },
      { inputValue: '', attachments: [{ key: 'pdf', name: 'report.pdf', status: 'ready' as const }] },
    ]) {
      view.rerender(<ChatInput {...callbacks} connectorId={source.selection} {...blocked} />);
      const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
      fireEvent.keyDown(input, { key: 'Enter' });
      fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true, shiftKey: true });
      expect(screen.getByRole<HTMLButtonElement>('button', { name: /workspace\.(send|queue)Message/ }).disabled).toBe(true);
    }
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
    expect(callbacks.onSend).not.toHaveBeenCalled();
  });

  it('provides distinct sharing disclosures for all supported languages', () => {
    for (const field of ['sharing', 'choose', 'preview'] as const) {
      const hints = SUPPORTED_LANGUAGES.map(({ code }) => chatConnectorLabels(code)[field]);
      expect(new Set(hints).size).toBe(10);
      expect(hints.every(hint => hint.trim())).toBe(true);
    }
  });
});

describe('read-only references', () => {
  const labels = referencePickerLabels('en-US');
  const add = () => fireEvent.click(screen.getByRole('button', { name: 'workspace.composer.addContext' }));

  it.each([false, true])('keeps the exact reference through question edits without changing host or tool scope (mobile: %s)', async mobile => {
    if (mobile) vi.stubGlobal('innerWidth', 375);
    const callbacks = { ...props(), selectedTargetIds: ['host-a'], onConnectorChange: vi.fn() };
    const value = mobile ? `local:Guide_a-1:00045:${'ab'.repeat(32)}:31` : 'ops_plan:9007199254740993';
    const marker = mobile ? `@block:${value}` : `@record:${value}`;
    const label = mobile ? 'Guide, section 31' : 'Nightly checks';
    const post = vi.spyOn(request, 'post').mockImplementation(async path => ({ code: 200, data: { items: [
      path === '/v1/knowledge/retrieve' ? { blockRef: value, source: 'LOCAL', title: label } : { ref: value, title: label },
    ] } }));
    function Composer() {
      const [value, setValue] = useState('review');
      return <ChatInput {...callbacks} inputValue={value} extensionsAllowed={false}
        resourceScopeLocked={mobile} executionMode={mobile ? 'PLAN' : 'BUILD'} enableTools={!mobile}
        onInputChange={next => { callbacks.onInputChange(next); setValue(next); }} />;
    }
    const view = render(<ConfigProvider theme={{ token: { motion: false } }}><Composer /></ConfigProvider>);
    const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
    add();
    const role = mobile ? 'button' : 'menuitem';
    expect(post).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByRole(role, { name: labels.add }));
    const picker = within(await screen.findByRole('dialog'));
    expect(picker.getByText(labels.add)).toBeTruthy();
    fireEvent.change(picker.getByRole('combobox', { name: 'Reference type' }), { target: { value: mobile ? 'local' : 'OPS_PLAN' } });
    if (mobile) {
      const search = picker.getByRole('textbox', { name: 'Search local knowledge' });
      fireEvent.change(search, { target: { value: 'guide' } });
      fireEvent.keyDown(search, { key: 'Enter' });
    }
    fireEvent.click(await picker.findByRole('radio', { name: new RegExp(label) }));
    expect(callbacks.onInputChange).not.toHaveBeenCalled();
    fireEvent.click(picker.getByRole('button', { name: 'common.confirm' }));
    expect(callbacks.onInputChange).toHaveBeenCalledExactlyOnceWith(`${marker} review`);
    expect(input.value).toBe('review');
    expect(view.container.innerHTML).not.toContain(marker);
    expect(within(view.container).getByText(labels.readOnly)).toBeTruthy();
    await waitFor(() => expect(document.activeElement).toBe(input));
    fireEvent.change(input, { target: { value: 'review tomorrow' } });
    expect(callbacks.onInputChange).toHaveBeenLastCalledWith(`${marker} review tomorrow`);
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.sendMessage' }).disabled).toBe(false);
    add();
    for (const name of [chatConnectorLabels('en-US').useSource, 'workspace.composer.useSkill', 'workspace.composer.useMcp', 'workspace.composer.useKnowledge']) {
      const choice = await screen.findByRole(role, { name });
      expect(mobile ? (choice as HTMLButtonElement).disabled : choice.getAttribute('aria-disabled') === 'true').toBe(true);
    }
    if (mobile) fireEvent.click(screen.getByRole('button', { name: 'common.close' }));
    else fireEvent.keyDown(window, { key: 'Escape', keyCode: 27 });
    fireEvent.click(screen.getByRole('button', { name: `common.remove: ${label}` }));
    expect(callbacks.onInputChange).toHaveBeenLastCalledWith('review tomorrow');
    expect(callbacks.onSelectedTargetIdsChange).not.toHaveBeenCalled();
    expect(callbacks.onEnableToolsChange).not.toHaveBeenCalled();
    expect(callbacks.onConnectorChange).not.toHaveBeenCalled();
    expect(callbacks.onSend).not.toHaveBeenCalled();
  });

  it('allows investigation and queue drafts, restores a localized tag and blocks empty, unavailable or mixed references', async () => {
    vi.stubGlobal('innerWidth', 375);
    vi.spyOn(request, 'post').mockResolvedValue({ code: 200, data: { items: [] } });
    const callbacks = { ...props(), connectorDisabled: true, extensionsAllowed: false, onConnectorChange: vi.fn() };
    const view = render(<ChatInput {...callbacks} isStreaming />);
    add();
    const reference = await screen.findByRole<HTMLButtonElement>('button', { name: labels.add });
    expect(reference.disabled).toBe(false);
    fireEvent.click(reference);
    const picker = within(await screen.findByRole('dialog', { name: labels.add }));
    fireEvent.click(picker.getByRole('button', { name: 'common.close' }));
    expect(callbacks.onInputChange).not.toHaveBeenCalled();
    view.rerender(<ChatInput {...callbacks} isStreaming inputValue="@record:security_scan:42 review" />);
    expect(screen.getByRole('button', { name: `common.remove: ${labels.record}` })).toBeTruthy();
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.queueMessage' }).disabled).toBe(false);
    const block = `@block:local:Guide:12:${'a'.repeat(64)}:3`;
    for (const invalid of [
      { inputValue: '@record:ops:1 ' },
      { inputValue: '@record:ops:1 review', enableTools: false },
      { inputValue: '@record:ops:1 @knowledge:kb_team review' },
      { inputValue: `@mcp:ext_${'a'.repeat(40)} ${block} review` },
      { inputValue: `${block} @record:ops:1 review` },
      { inputValue: `${block} review`, connectorId: 'external' },
    ]) {
      view.rerender(<ChatInput {...callbacks} {...invalid} />);
      fireEvent.keyDown(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { key: 'Enter', metaKey: true });
      expect(screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.sendMessage' }).disabled).toBe(true);
    }
    expect(screen.getByRole('button', { name: `common.remove: ${labels.block}` })).toBeTruthy();
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
    expect(callbacks.onSend).not.toHaveBeenCalled();
  });
});

describe('attachment composer', () => {
  it('groups attachment upload and MCP, Skill, and knowledge choices in the plus menu', async () => {
    const callbacks = props();
    const view = render(<ChatInput {...callbacks} />);
    fireEvent.click(screen.getByRole('button', { name: 'workspace.composer.addContext' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'workspace.composer.upload' }));
    fireEvent.change(screen.getByLabelText('chat.attachments.add', { selector: 'input' }), {
      target: { files: [new File(['log'], 'server.log')] },
    });
    expect(callbacks.onAddAttachments).toHaveBeenCalledOnce();

    fireEvent.click(screen.getByRole('button', { name: 'workspace.composer.addContext' }));
    expect(await screen.findByRole('menuitem', { name: 'workspace.composer.useMcp' })).toBeTruthy();
    expect(screen.getByRole('menuitem', { name: 'workspace.composer.useSkill' })).toBeTruthy();
    expect(screen.getByRole('menuitem', { name: 'workspace.composer.useKnowledge' })).toBeTruthy();
    view.unmount();
  });

  it('uses a selected Skill directive in the current draft', async () => {
    vi.mocked(getChatSkills).mockResolvedValue({ code: 200, data: [
      { id: `ext_${'a'.repeat(40)}`, name: 'handoff' },
    ], message: '' });
    const callbacks = props();
    const view = renderDraft(callbacks);
    fireEvent.click(screen.getByRole('button', { name: 'workspace.composer.addContext' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'workspace.composer.useSkill' }));
    await openResourceSelect();
    fireEvent.click(await screen.findByText('handoff'));
    fireEvent.click(screen.getByRole('button', { name: 'common.confirm' }));
    expect(callbacks.onInputChange).toHaveBeenCalledWith(`@skill:ext_${'a'.repeat(40)} review`);
    const composer = within(view.container);
    expect(composer.getByText('handoff', { selector: '.ant-tag' })).toBeTruthy();
    const input = composer.getByRole('textbox', { name: 'workspace.messageInput' }) as HTMLTextAreaElement;
    expect(input.value).toBe('review');
    fireEvent.change(input, { target: { value: 'review next shift' } });
    expect(callbacks.onInputChange).toHaveBeenLastCalledWith(`@skill:ext_${'a'.repeat(40)} review next shift`);
    fireEvent.click(composer.getByLabelText('common.remove: handoff'));
    expect(callbacks.onInputChange).toHaveBeenLastCalledWith('review next shift');
    expect(composer.queryByText('handoff')).toBeNull();
  });

  it('adds only a chat-eligible MCP connection and preserves the tool preference', async () => {
    const id = `ext_${'b'.repeat(40)}`;
    vi.mocked(getChatMcpConnections).mockResolvedValue({ code: 200, data: [{ id, name: 'Public catalog' }], message: '' });
    const callbacks = props();
    const view = renderDraft(callbacks);
    fireEvent.click(screen.getByRole('button', { name: 'workspace.composer.addContext' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'workspace.composer.useMcp' }));
    await openResourceSelect();
    fireEvent.click(await screen.findByText('Public catalog'));
    fireEvent.click(screen.getByRole('button', { name: 'common.confirm' }));
    expect(callbacks.onEnableToolsChange).not.toHaveBeenCalled();
    expect(callbacks.onInputChange).toHaveBeenCalledWith(`@mcp:${id} review`);
    expect(within(view.container).getByText('Public catalog', { selector: '.ant-tag' })).toBeTruthy();
  });

  it('adds a selected knowledge base and explicit search-by-id guidance', async () => {
    vi.mocked(getKnowledgeBases).mockResolvedValue({ code: 200, data: [
      { id: 'kb_team', scope: 'SHARED', ownerUserId: null, name: 'Team handbook', description: null,
        enabled: true, readonly: false, agentKeys: [], entryCount: 2, version: 1, createdAt: null, updatedAt: null },
    ], message: '' });
    const callbacks = props();
    const view = renderDraft(callbacks);
    fireEvent.click(screen.getByRole('button', { name: 'workspace.composer.addContext' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'workspace.composer.useKnowledge' }));
    await openResourceSelect();
    fireEvent.click(await screen.findByText('Team handbook'));
    fireEvent.click(screen.getByRole('button', { name: 'common.confirm' }));
    expect(callbacks.onInputChange).toHaveBeenCalledWith('@knowledge:kb_team review');
    expect(within(view.container).getByText('Team handbook', { selector: '.ant-tag' })).toBeTruthy();
  });

  it('keeps one host entry with a clear global or cluster default and a selected count', () => {
    const callbacks = props();
    const view = render(<ChatInput {...callbacks} />);
    expect(screen.getByRole('button', { name: 'workspace.chooseTargets' }).textContent).toContain('workspace.targetScope.global');
    view.rerender(<ChatInput {...callbacks} defaultTargetScope="cluster" />);
    expect(screen.getByRole('button', { name: 'workspace.chooseTargets' }).textContent).toContain('workspace.targetScope.cluster');
    view.rerender(<ChatInput {...callbacks} selectedTargetIds={['host']} targetSelectionMode="selected" />);
    expect(screen.getByRole('button', { name: 'workspace.chooseTargets' }).textContent).toContain('workspace.targetScope.selected');
    expect(screen.queryByText(/workspace.targetScope.once|workspace.targetScope.session/)).toBeNull();
  });
  it('keeps the host selector mounted without flicker while session admission is loading', () => {
    const callbacks = props();
    const view = render(<ChatInput {...callbacks} resourceScopeLocked resourceScopeLoading />);
    const btn = screen.getByRole('button', { name: 'workspace.chooseTargets' }) as HTMLButtonElement;
    expect(btn.disabled).toBe(true);
    view.rerender(<ChatInput {...callbacks} resourceScopeLocked={false} resourceScopeLoading={false} />);
    expect((screen.getByRole('button', { name: 'workspace.chooseTargets' }) as HTMLButtonElement).disabled).toBe(false);
  });
  it('shows chat-only selection and exposes clear and default without a persistence switch', () => {
    const callbacks = props();
    const reset = vi.fn();
    render(<ChatInput {...callbacks} targetSelectionMode="explicit-empty" onResetTargetSelection={reset} />);
    expect(screen.getByText(/workspace.targetScope.explicit-empty/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'workspace.chooseTargets' }));
    fireEvent.click(screen.getByRole('button', { name: 'workspace.targetScope.clear' }));
    expect(callbacks.onSelectedTargetIdsChange).toHaveBeenCalledWith([]);
    fireEvent.click(screen.getByRole('button', { name: 'workspace.targetScope.reset' }));
    expect(reset).toHaveBeenCalledOnce();
    expect(screen.queryByRole('switch')).toBeNull();
  });
  it('distinguishes a host from a matching group and deselects shared members from either branch', async () => {
    const callbacks = props();
    const groups = [
      { key: 'cluster_7', value: 'cluster_7', title: 'Group', selectable: false, children: [
        { key: 'first', value: 'cluster_7', title: 'First' }, { key: 'other', value: 'b', title: 'Other' },
      ] },
      { key: 'cluster_8', value: 'cluster_8', title: 'Shared', selectable: false, children: [
        { key: 'second', value: 'cluster_7', title: 'Second' },
      ] },
      { key: 'ungrouped', value: 'ungrouped', title: 'Standalone', selectable: false, children: [
        { key: 'last', value: 'ungrouped', title: 'Last' },
      ] },
    ];
    function Picker() {
      const [ids, setIds] = useState<string[]>([]);
      return <ChatInput {...callbacks} targetTreeData={groups} selectedTargetIds={ids}
        onSelectedTargetIdsChange={next => { setIds(next); callbacks.onSelectedTargetIdsChange(next); }} />;
    }
    render(<Picker />);
    fireEvent.click(screen.getByRole('button', { name: 'workspace.chooseTargets' }));
    fireEvent.mouseDown(await screen.findByRole('combobox', { name: 'chat.selectTargets' }));
    const toggle = (title: string) => fireEvent.click(screen.getByText(title, { selector: '.ant-select-tree-title' }));
    toggle('First');
    expect(callbacks.onSelectedTargetIdsChange).toHaveBeenLastCalledWith(['cluster_7']);
    toggle('Last');
    expect(callbacks.onSelectedTargetIdsChange).toHaveBeenLastCalledWith(['cluster_7', 'ungrouped']);
    toggle('Second');
    expect(callbacks.onSelectedTargetIdsChange).toHaveBeenLastCalledWith(['ungrouped']);
  });
  it('accepts picker/drop files and exposes upload status/removal while preventing send and Enter', () => {
    const callbacks = props();
    const view = render(<ChatInput {...callbacks} attachments={[{ key: 'pending', name: 'server.log', status: 'uploading' }]} />);
    expect((screen.getByRole('button', { name: 'workspace.sendMessage' }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.keyDown(screen.getByRole('textbox'), { key: 'Enter' });
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
    expect(screen.getByText('chat.attachments.uploading')).toBeTruthy();
    expect(screen.getByText('chat.attachments.taskRequired')).toBeTruthy();
    const file = new File(['log'], 'server.log');
    fireEvent.change(screen.getByLabelText('chat.attachments.add', { selector: 'input' }), { target: { files: [file] } });
    expect(callbacks.onAddAttachments).toHaveBeenCalledWith([file]);
    fireEvent.drop(view.container.querySelector('.workspace-composer')!, { dataTransfer: { types: ['Files'], files: [file] } });
    expect(callbacks.onAddAttachments).toHaveBeenCalledTimes(2);
    fireEvent.click(screen.getByRole('button', { name: 'chat.attachments.remove' }));
    expect(callbacks.onRemoveAttachment).toHaveBeenCalledWith('pending');
  });
  it('blocks sending and explains why when AI is not ready', () => {
    const callbacks = props();
    render(<ChatInput {...callbacks} blocked blockedHint="Configure AI providers to start chatting" />);
    const send = screen.getByRole('button', { name: 'workspace.sendMessage' }) as HTMLButtonElement;
    expect(send.disabled).toBe(true);
    expect(screen.getByRole('textbox').getAttribute('placeholder')).toBe('workspace.aiBlockedPlaceholder');
    fireEvent.keyDown(screen.getByRole('textbox'), { key: 'Enter' });
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
    expect(callbacks.onSend).not.toHaveBeenCalled();
  });

  it('keeps an empty message disabled without ready attachments and blocks failed files', () => {
    const callbacks = props();
    const view = render(<ChatInput {...callbacks} attachments={[{ key: 'bad', name: 'photo.png', status: 'failed', error: 'unsupported' }]} />);
    expect(screen.getByText('chat.attachments.unsupported')).toBeTruthy();
    expect((screen.getByRole('button', { name: 'workspace.sendMessage' }) as HTMLButtonElement).disabled).toBe(true);
    view.rerender(<ChatInput {...callbacks} inputValue="" />);
    expect((screen.getByRole('button', { name: 'workspace.sendMessage' }) as HTMLButtonElement).disabled).toBe(true);
  });

  it('keeps a limited original sendable and requires a structured result for the image hint', () => {
    const callbacks = props();
    const attachment = { id: 'stored', name: 'photo.png', mediaType: 'image/png', sizeBytes: 1024,
      sessionId: null, messageId: null, createdAt: '' };
    const item = { key: 'file', name: attachment.name, status: 'ready' as const, reused: true };
    const view = render(<ChatInput {...callbacks} inputValue="" attachments={[{ ...item, attachment: {
      ...attachment, parseStatus: 'SIZE_LIMIT', extractionCoverage: 'NONE',
    } }]} />);
    expect(screen.getByRole('button', { name: attachment.name, description: 'chat.attachments.sizeLimit' })).toBeTruthy();
    expect(screen.queryByText('chat.attachments.imageModelHint')).toBeNull();
    expect(screen.getByRole('button', { name: 'workspace.sendMessage' })).toMatchObject({ disabled: false });
    view.rerender(<ChatInput {...callbacks} attachments={[{ ...item, attachment: { ...attachment, parseStatus: 'IMAGE_READY' } }]} />);
    expect(screen.getByText('chat.attachments.unverified')).toBeTruthy();
    expect(screen.queryByText('chat.attachments.imageModelHint')).toBeNull();
    view.rerender(<ChatInput {...callbacks} attachments={[{ ...item, attachment: {
      ...attachment, parseStatus: 'IMAGE_READY', extractionCoverage: 'NONE',
    } }]} />);
    expect(screen.getByText('chat.attachments.imageReady')).toBeTruthy();
    expect(screen.getByText('chat.attachments.imageModelHint')).toBeTruthy();
  });

  it('allows sending a ready attachment without typed text', () => {
    const callbacks = props();
    render(<ChatInput {...callbacks} inputValue="" attachments={[{ key: 'pdf', name: 'report.pdf', status: 'ready' }]} />);
    expect(screen.getByText('chat.attachments.taskRequired')).toBeTruthy();
    expect((screen.getByRole('button', { name: 'workspace.sendMessage' }) as HTMLButtonElement).disabled).toBe(false);
  });
});

describe('configured model composer', () => {
  it('preserves a selected model across the provider reset and maps inheritance back to the chat sentinel', async () => {
    const callbacks = props();
    function Composer() {
      const [provider, setProvider] = useState('default');
      const [model, setModel] = useState('');
      return <><output data-testid="model-pair">{JSON.stringify([provider, model])}</output>
        <ChatInput {...callbacks} provider={provider} model={model}
          onProviderChange={next => { setProvider(next); setModel(''); callbacks.onProviderChange(next); }}
          onModelChange={next => { setModel(next); callbacks.onModelChange(next); }} /></>;
    }
    render(<Composer />);
    expect(screen.getByText('workspaceModels.inherit')).toBeTruthy();
    const select = screen.getByRole('combobox', { name: 'workspaceModels.label' });
    fireEvent.mouseDown(select);
    fireEvent.click(await screen.findByText('Internal model'));
    expect(screen.getByTestId('model-pair').textContent).toBe('["private-gateway","internal/v2"]');
    fireEvent.mouseDown(select);
    fireEvent.click(await screen.findByText('Other model'));
    expect(screen.getByTestId('model-pair').textContent).toBe('["other-gateway","other/v3"]');
    fireEvent.mouseDown(select);
    fireEvent.click(await screen.findByText('workspaceModels.inherit'));
    expect(screen.getByTestId('model-pair').textContent).toBe('["default",""]');
    expect(callbacks.onProviderChange).toHaveBeenLastCalledWith('default');
    expect(callbacks.onModelChange).toHaveBeenLastCalledWith('');
  });

  it('keeps one approval trigger across scopes and closes the previous consent before editing the next', async () => {
    const onChange = vi.fn();
    const policy = { enabled: true, levels: ['LOW', 'MEDIUM', 'HIGH'], mode: 'backend' } as const;
    const shared = { policy: { ...policy, levels: [...policy.levels] }, onChange };
    const view = render(<ChatInput {...props()} approval={shared} />);
    const trigger = () => screen.getByRole('button', { name: 'workspace.autoApprove.title' });
    const summary = trigger().textContent;
    fireEvent.click(trigger());
    expect(await screen.findByText('workspace.autoApprove.modePage')).toBeTruthy();
    view.rerender(<ChatInput {...props()} approval={{ ...shared, sessionId: 'incident',
      fixedScope: { label: 'Bound scope', hint: 'Server policy' } }} />);
    expect(trigger().textContent).toBe(summary);
    expect(trigger().getAttribute('aria-expanded')).toBe('false');
    expect(screen.queryByRole('switch')).toBeNull();
    fireEvent.click(trigger());
    expect(await screen.findByText('Server policy')).toBeTruthy();
    expect(screen.queryByText('workspace.autoApprove.modePage')).toBeNull();
    expect(screen.getAllByRole('switch')).toHaveLength(1);
    fireEvent.click(screen.getByRole('checkbox', { name: /workspace\.autoApprove\.risk\.high\.label/ }));
    expect(onChange).toHaveBeenCalledExactlyOnceWith({ enabled: true, levels: ['LOW', 'MEDIUM'], mode: 'backend' });
  });

  it('only edits external MCP consent in the selected existing chat, independent of command approval', async () => {
    const onChange = vi.fn();
    const path = '/v1/ai/auto-approve/external-mcp';
    const get = vi.spyOn(request, 'get').mockResolvedValue({ code: 200, data: { enabled: false, version: 2 } });
    const put = vi.spyOn(request, 'put').mockResolvedValue({ code: 200, data: { enabled: true, version: 3 } });
    const owner = { epoch: getSessionEpoch(), userId: 1 };
    const composer = (id: string | null) => (
      <VerifiedSessionContext.Provider value={owner}>
        <ChatInput {...props()} approval={{ sessionId: id, onChange,
          policy: { enabled: false, levels: ['LOW'], mode: 'frontend' } }} />
      </VerifiedSessionContext.Provider>
    );
    const { rerender } = render(composer(null));
    const open = () => fireEvent.click(screen.getByRole('button', { name: 'workspace.autoApprove.title' }));
    open();
    expect(await screen.findByText(/Applies to this chat when you send the first message/)).toBeTruthy();
    expect(screen.queryByRole('switch', { name: /MCP/ })).toBeNull();
    expect(get).not.toHaveBeenCalled();
    rerender(composer('chat'));
    open();
    const mcp = await screen.findByRole<HTMLButtonElement>('switch', { name: /MCP/ });
    await waitFor(() => expect(mcp.disabled).toBe(false));
    expect(get).toHaveBeenCalledExactlyOnceWith(path, { params: { sessionId: 'chat' } });
    await act(async () => { fireEvent.click(mcp); });
    expect(put).toHaveBeenCalledExactlyOnceWith(path, { enabled: true, version: 2 }, { params: { sessionId: 'chat' } });
    expect(onChange).not.toHaveBeenCalled();
    expect(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }).getAttribute('aria-checked')).toBe('false');
  });

  it('omits the unused display mask hint button and exposes unified Model+Effort and Auto-Approve popovers', async () => {
    const onEffort = vi.fn();
    const onAutoApprove = vi.fn();
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null);
    render(
      <ChatInput
        {...props()}
        reasoningEffort=""
        onReasoningEffortChange={onEffort}
        approval={{ policy: { enabled: false, levels: ['LOW', 'MEDIUM'], mode: 'frontend' }, onChange: onAutoApprove }}
      />,
    );
    expect(screen.queryByRole('button', { name: 'workspace.displayMaskHint' })).toBeNull();
    const modelCombo = screen.getByRole('combobox', { name: 'workspaceModels.label' });
    fireEvent.mouseDown(modelCombo);
    fireEvent.click(await screen.findByRole('radio', { name: 'workspace.reasoningEffort.high' }));
    expect(onEffort).toHaveBeenCalledWith('high');

    const autoApproveTrigger = screen.getByRole('button', { name: 'workspace.autoApprove.title' });
    fireEvent.click(autoApproveTrigger);
    const toggle = await screen.findByRole('switch', { name: 'workspace.autoApprove.toggle' });
    fireEvent.click(toggle);
    expect(onAutoApprove).toHaveBeenCalledWith({ enabled: true, levels: ['LOW', 'MEDIUM'], mode: 'frontend' });
    fireEvent.click(screen.getByRole('button', { name: /workspace\.autoApprove\.openRiskSettings/ }));
    expect(window.location.search).toContain('settings=security');
    openSpy.mockRestore();
  });
});

describe('follow-up composer', () => {
  it('allows queue but blocks steer shortcuts and buttons without a verified run ID', () => {
    const callbacks = props();
    const view = render(<ChatInput {...callbacks} isStreaming steerBlocked />);
    const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
    fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true });
    fireEvent.keyDown(input, { key: 'Enter', metaKey: true });
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'workspace.queueMessage' }));
    expect(callbacks.onSend).toHaveBeenCalledOnce();
    view.rerender(<ChatInput {...callbacks} isStreaming steerBlocked followUpMode="steer" />);
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.steerMessage' }).disabled).toBe(true);
  });
  it('blocks IME confirmation, key repeats and clicks in flight but keeps the draft editable', () => {
    const callbacks = props();
    const view = render(<ChatInput {...callbacks} isStreaming />);
    const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
    const button = screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.queueMessage' });
    fireEvent.compositionStart(input);
    fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true });
    fireEvent.compositionEnd(input);
    fireEvent.keyDown(input, { key: 'Enter', keyCode: 229 });
    fireEvent.keyDown(input, { key: 'Enter', isComposing: true });
    fireEvent.keyDown(input, { key: 'Enter', metaKey: true, repeat: true });
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
    view.rerender(<ChatInput {...callbacks} isStreaming deliveryPending />);
    fireEvent.click(button);
    fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true });
    fireEvent.change(input, { target: { value: 'replacement' } });
    expect(button.disabled).toBe(true);
    expect(callbacks.onInputChange).toHaveBeenCalledWith('replacement');
    expect(callbacks.onSend).not.toHaveBeenCalled();
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
  });
  it('keeps a send action beside stop and switches between queue and steer', () => {
    const callbacks = props();
    const change = vi.fn();
    render(<ChatInput {...callbacks} isStreaming followUpMode="queue" onFollowUpModeChange={change} />);
    expect(screen.getByRole('radio', { name: 'workspace.followUpQueue' })).toBeTruthy();
    expect(screen.getByRole('radio', { name: 'workspace.followUpSteer' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'workspace.queueMessage' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'ai.chat.stop' })).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'workspace.queueMessage' }));
    expect(callbacks.onSend).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByRole('radio', { name: 'workspace.followUpSteer' }));
    expect(change).toHaveBeenCalledWith('steer');
  });
});

describe('execution mode composer', () => {
  it('defaults to Build and exposes a separate accessible mode group', async () => {
    render(<ChatInput {...props()} onExecutionModeChange={vi.fn()}
      agentKey="expert" agentOptions={[{ value: 'expert', label: 'Expert' }]} onAgentChange={vi.fn()} />);
    expect(screen.getByRole('group', { name: 'workspace.executionMode.label' })).toBeTruthy();
    expect((screen.getByRole('radio', { name: 'workspace.executionMode.BUILD' }) as HTMLInputElement).checked).toBe(true);
    expect((screen.getByRole('radio', { name: 'workspace.executionMode.PLAN' }) as HTMLInputElement).checked).toBe(false);
    expect(screen.getByRole('combobox', { name: 'workspace.agent' })).toBeTruthy();
    expect(screen.getByRole('combobox', { name: 'workspaceModels.label' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'workspace.executionMode.help' })).toBeNull();
  });

  it('switches only the preference without sending, changing the agent, model or host scope', () => {
    const callbacks = props();
    const onAgentChange = vi.fn();
    const onExecutionModeChange = vi.fn();
    function Composer() {
      const [mode, setMode] = useState<'PLAN' | 'BUILD'>('BUILD');
      return <ChatInput {...callbacks} executionMode={mode} onAgentChange={onAgentChange}
        onExecutionModeChange={next => { setMode(next); onExecutionModeChange(next); }} />;
    }
    render(<Composer />);
    fireEvent.click(screen.getByRole('radio', { name: 'workspace.executionMode.PLAN' }));
    expect(onExecutionModeChange).toHaveBeenCalledWith('PLAN');
    expect(callbacks.onSend).not.toHaveBeenCalled();
    expect(callbacks.onKeyDown).not.toHaveBeenCalled();
    expect(callbacks.onProviderChange).not.toHaveBeenCalled();
    expect(callbacks.onModelChange).not.toHaveBeenCalled();
    expect(callbacks.onSelectedTargetIdsChange).not.toHaveBeenCalled();
    expect(onAgentChange).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('radio', { name: 'workspace.executionMode.PLAN' }));
    expect(onExecutionModeChange).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByRole('radio', { name: 'workspace.executionMode.BUILD' }));
    expect(onExecutionModeChange).toHaveBeenLastCalledWith('BUILD');
    fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' }));
    expect(callbacks.onSend).toHaveBeenCalledOnce();
  });

  it.each([{ loading: true, isStreaming: false }, { loading: false, isStreaming: true }])(
    'locks the mode while a request is active: %j', active => {
      const change = vi.fn();
      render(<ChatInput {...props()} {...active} executionMode="PLAN" onExecutionModeChange={change} />);
      const build = screen.getByRole('radio', { name: 'workspace.executionMode.BUILD' }) as HTMLInputElement;
      expect(build.disabled).toBe(true);
      fireEvent.click(build);
      expect(change).not.toHaveBeenCalled();
    },
  );
});
