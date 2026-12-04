import { createRef, useState } from 'react';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ComponentRef } from 'react';
import { Input } from 'antd';
import ChatInput from './ChatInput';
import { getChatMcpConnections, getExtensions } from '../../../api/extensions';
import { getKnowledgeBases } from '../../../api/customKnowledge';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({
  status: 'ready', failedProviders: [], configurationUnavailable: false,
  groups: [
    { provider: 'private-gateway', models: [{ provider: 'private-gateway', model: 'internal/v2', label: 'Internal model' }] },
    { provider: 'other-gateway', models: [{ provider: 'other-gateway', model: 'other/v3', label: 'Other model' }] },
  ],
}) }));
vi.mock('../../../components/conversation/AttachmentPreview', () => ({ default: () => null }));
vi.mock('../../../api/extensions', () => ({ getExtensions: vi.fn(), getChatMcpConnections: vi.fn() }));
vi.mock('../../../api/customKnowledge', () => ({ getKnowledgeBases: vi.fn() }));
beforeEach(() => vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} }));
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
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
    vi.mocked(getExtensions).mockResolvedValue({ code: 200, data: [
      { id: `ext_${'a'.repeat(40)}`, kind: 'SKILL', name: 'handoff', sourceUrl: null,
        enabled: true, approvalMode: 'EACH_CALL', revision: 1, definitionJson: null },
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

  it('omits the unused display mask hint button and exposes unified Model+Effort and Auto-Approve popovers', async () => {
    const onEffort = vi.fn();
    const onAutoApprove = vi.fn();
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null);
    render(
      <ChatInput
        {...props()}
        reasoningEffort=""
        onReasoningEffortChange={onEffort}
        autoApprove={{ enabled: false, levels: ['LOW', 'MEDIUM'], mode: 'frontend' }}
        onAutoApproveChange={onAutoApprove}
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
