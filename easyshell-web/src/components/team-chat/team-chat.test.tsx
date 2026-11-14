/// <reference types="node" />
import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { readFileSync } from 'node:fs';
import type { TeamMessage, TeamParticipant, TeamSession, TeamWork } from '../../types/aiTeam';
import { ParticipantPanel, TeamConversationHeader, TeamConversationView, TeamMessageList, TeamWorkStatus } from './index';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (_: string, options: { defaultValue: string }) => options.defaultValue }) }));
afterEach(cleanup);

const session: TeamSession = {
  id: 'session', title: 'Team', mode: 'GROUP', resourceAgentId: null, coordinatorParticipantId: 'coordinator',
  revision: '1', archivedAt: null,
  qualification: { historyReadable: true, messageStoreAvailable: true, conversationAvailable: true, executionAvailable: false, reason: 'MESSAGE_STORE_ONLY' },
};
function message(id: string, override: Partial<TeamMessage> = {}): TeamMessage {
  return {
    id, sessionId: session.id, messageSeq: id, topicId: 'topic', kind: 'TEXT', content: 'Body', mentions: [], replyToMessageId: null,
    createdAt: '2026-11-14T12:00:00Z',
    sender: { kind: 'USER', userId: 'actual-user', participantId: 'participant', agentIdentityId: null, producer: null, displayNameSnapshot: 'Actual user' },
    provenance: { type: 'USER_SUBMISSION', receptionOperationId: 'reception', eventId: null, producer: null, legacyMessageId: null, workItemId: null, runId: null, callId: null },
    ...override,
  };
}
const participant: TeamParticipant = {
  id: 'expert', sessionId: session.id, kind: 'AGENT', userId: null, agentIdentityId: 'registered-expert', role: 'EXPERT', state: 'ACTIVE',
  displayNameSnapshot: 'Expert name', joinedAt: '', leftAt: null, revision: '1',
};
function work(id: string, override: Partial<TeamWork> = {}): TeamWork {
  return { id, sessionId: session.id, topicId: 'topic', state: 'RUNNING', outcome: null, revision: '1', activeRunId: 'run', callsAdmitted: '1', reservedTokens: '100', consumedTokens: '0', createdAt: '', deadlineAt: '', ...override };
}

describe('team conversation display boundaries', () => {
  it('shows each qualification independently without promising execution', () => {
    const { container } = render(<TeamConversationHeader session={session} />);
    expect(container.querySelector('[data-qualification="messageStoreAvailable"]')?.textContent).toBe('消息存储可用');
    expect(container.querySelector('[data-qualification="conversationAvailable"]')?.textContent).toBe('对话能力可用');
    expect(container.querySelector('[data-qualification="executionAvailable"]')?.textContent).toBe('执行能力不可用');
    expect(screen.getByText('MESSAGE_STORE_ONLY')).toBeTruthy();
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('does not infer strict reservation when budget mode is absent or unrecognized', () => {
    const { rerender } = render(<TeamConversationHeader session={session} />);
    expect(screen.getByText('预算模式：服务端尚未报告，无法确定费用约束。')).toBeTruthy();
    expect(screen.queryByText('预算模式：严格预留')).toBeNull();
    rerender(<TeamConversationHeader session={{ ...session, budgetMode: 'FUTURE_MODE' as TeamSession['budgetMode'] }} />);
    expect(screen.getByText('预算模式：服务端尚未报告，无法确定费用约束。')).toBeTruthy();
  });

  it('shows server-reported actual usage risks before sending without adding confirmation', () => {
    render(<TeamConversationHeader session={{ ...session, qualification: { ...session.qualification, budgetMode: 'ACTUAL_USAGE' } }} />);
    expect(screen.getByText('预算模式：实际用量')).toBeTruthy();
    const warning = screen.getByRole('alert');
    expect(warning.textContent).toContain('输入 token 数与最终费用事前未知');
    expect(warning.textContent).toContain('每项团队分析最多调用模型 4 次');
    expect(warning.textContent).toContain('供应商可能不返回 usage');
    expect(warning.textContent).toContain('预留 token 为 0 不代表零费用');
    expect(warning.textContent).not.toContain('主机执行');
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('accepts session-level mode and prefers qualification when both are reported', () => {
    const { rerender } = render(<TeamConversationHeader session={{ ...session, budgetMode: 'ACTUAL_USAGE' }} />);
    expect(screen.getByText('预算模式：实际用量')).toBeTruthy();
    rerender(<TeamConversationHeader session={{ ...session, budgetMode: 'ACTUAL_USAGE', qualification: { ...session.qualification, budgetMode: 'STRICT' } }} />);
    expect(screen.getByText('预算模式：严格预留')).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('does not present zero reservations as zero cost for actual-usage work', () => {
    render(<TeamWorkStatus works={[work('actual', { budgetMode: 'ACTUAL_USAGE', reservedTokens: '0', consumedTokens: '0' })]} />);
    expect(screen.getByText('预算模式：实际用量')).toBeTruthy();
    expect(screen.getByRole('alert').textContent).toContain('预留 token 为 0 不代表零费用');
  });

  it('provides matching safety disclosures in both locales', () => {
    for (const locale of ['zh-CN', 'en-US']) {
      const translations = JSON.parse(readFileSync(`src/i18n/locales/${locale}.json`, 'utf8'));
      expect(Object.keys(translations.teamChat.budget).sort()).toEqual(['actualUsage', 'actualUsageWarning', 'strict', 'unknown']);
      expect(translations.teamChat.budget.actualUsageWarning).toContain('4');
      expect(translations.teamChat.budget.actualUsageWarning).toContain('usage');
    }
  });

  it('attributes USER to the actual sender, AGENT to its sender, and legacy to unknown even with an apparent self sender', () => {
    const own = message('own');
    const other = message('other', { sender: { ...own.sender!, userId: 'other-user', displayNameSnapshot: 'Other user' } });
    const agent = message('agent', { kind: 'RESULT', sender: { kind: 'AGENT', userId: null, participantId: 'expert', agentIdentityId: 'registered-expert', producer: 'ORCHESTRATOR', displayNameSnapshot: 'Actual expert' }, provenance: { ...own.provenance, type: 'AGENT_RUN', runId: 'run', callId: 'call' } });
    const legacy = message('legacy', { provenance: { ...own.provenance, type: 'LEGACY_UNATTRIBUTED' } });
    render(<TeamMessageList messages={[own, other, agent, legacy]} currentUserId="actual-user" />);
    const rows = screen.getAllByRole('article');
    expect(within(rows[0]).getByText('Actual user')).toBeTruthy();
    expect(within(rows[0]).getByText('你')).toBeTruthy();
    expect(within(rows[1]).queryByText('你')).toBeNull();
    expect(within(rows[2]).getByText('Actual expert')).toBeTruthy();
    expect(within(rows[2]).getByText('Agent')).toBeTruthy();
    expect(within(rows[2]).queryByText('你')).toBeNull();
    expect(within(rows[3]).getByText('来源未知')).toBeTruthy();
    expect(within(rows[3]).queryByText('Actual user')).toBeNull();
    expect(within(rows[3]).queryByText('你')).toBeNull();
  });

  it('renders progress and results as separate historical kinds without inferring busy activity', () => {
    render(<TeamMessageList messages={[message('progress', { kind: 'PROGRESS' }), message('result', { kind: 'RESULT' })]} />);
    expect(screen.getByText('进展记录')).toBeTruthy();
    expect(screen.getByText('结果')).toBeTruthy();
    expect(screen.queryByRole('progressbar')).toBeNull();
    expect(screen.queryByText('运行中')).toBeNull();
    expect(document.querySelector('[aria-busy="true"]')).toBeNull();
  });

  it('masks Markdown and names without interpreting source content as actionable HTML', () => {
    const input = message('source', { content: '**password=display-secret**\n\n<button onclick="alert(1)">Run source</button>', sender: { ...message('base').sender!, displayNameSnapshot: 'token=name-secret' } });
    const { container } = render(<TeamMessageList messages={[input]} />);
    expect(container.querySelector('strong')?.textContent).toBe('token=***');
    expect(container.querySelector('.markdown-container')?.textContent).toContain('password=');
    expect(screen.queryByRole('button')).toBeNull();
    expect(container.innerHTML).not.toContain('display-secret');
    expect(container.innerHTML).not.toContain('name-secret');
    expect(input.content).toContain('display-secret');
  });

  it('emits typed reply and ADDRESS references only on explicit button clicks', () => {
    const onReply = vi.fn();
    const onAddress = vi.fn();
    render(<><TeamMessageList messages={[message('reply-id')]} onReply={onReply} /><ParticipantPanel participants={[participant, { ...participant, id: 'left', state: 'LEFT' }]} onAddress={onAddress} /></>);
    expect(onReply).not.toHaveBeenCalled();
    expect(onAddress).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: '回复' }));
    fireEvent.click(screen.getByRole('button', { name: '指定接收人' }));
    expect(onReply).toHaveBeenCalledExactlyOnceWith({ replyToMessageId: 'reply-id', topicId: 'topic' });
    expect(onAddress).toHaveBeenCalledExactlyOnceWith({ participantId: 'expert', purpose: 'ADDRESS' });
    expect(screen.getByText('专家 · 已加入')).toBeTruthy();
    expect(screen.getByText('专家 · 已离开')).toBeTruthy();
  });

  it('displays the resource representative without an ADDRESS action', () => {
    const onAddress = vi.fn();
    render(<ParticipantPanel participants={[{ ...participant, id: 'resource', role: 'RESOURCE_REPRESENTATIVE', displayNameSnapshot: 'Host' }]} onAddress={onAddress} />);
    expect(screen.getByText('Host')).toBeTruthy();
    expect(screen.queryByRole('button', { name: '指定接收人' })).toBeNull();
    expect(onAddress).not.toHaveBeenCalled();
  });

  it('does not offer tree cancellation for a child work item', () => {
    const cancel = vi.fn();
    render(<TeamWorkStatus works={[work('child', { state: 'RUNNING', root: false })]} onRequestCancel={cancel} />);
    expect(screen.queryByRole('button', { name: '请求取消' })).toBeNull();
    expect(cancel).not.toHaveBeenCalled();
  });

  it('shows only the fixed usage warning for reported over-reservation', () => {
    const { container } = render(<TeamWorkStatus works={[work('over', { usageOverReservation: true }), work('unknown'), work('normal', { usageOverReservation: false })]} />);
    expect(screen.getAllByText('模型报告的用量超出了预留额度。')).toHaveLength(1);
    expect(container.textContent).not.toContain('100');
    expect(container.textContent).not.toContain('error_reason');
  });

  it('keeps UNKNOWN unresolved, exposes inspection, and describes cancellation as a request', () => {
    const onInspectWork = vi.fn();
    const onRequestCancel = vi.fn();
    render(<TeamWorkStatus works={[work('unknown', { state: 'FINISHED', outcome: 'UNKNOWN' }), work('cancelling', { state: 'CANCELLING' }), work('running')]} onInspectWork={onInspectWork} onRequestCancel={onRequestCancel} />);
    expect(screen.getByText('请查证实际执行结果；不会自动重试。')).toBeTruthy();
    expect(screen.getByText('取消请求不代表远端执行已经停止。')).toBeTruthy();
    expect(screen.getAllByRole('button', { name: '请求取消' })).toHaveLength(1);
    fireEvent.click(screen.getAllByRole('button', { name: '查证状态' })[0]);
    expect(onInspectWork).toHaveBeenCalledExactlyOnceWith('unknown');
    fireEvent.click(screen.getByRole('button', { name: '请求取消' }));
    expect(onRequestCancel).toHaveBeenCalledExactlyOnceWith('running');
    expect(screen.queryByText('已取消')).toBeNull();
    expect(screen.queryByText('重试')).toBeNull();
  });

  it('preserves readable history when execution is unavailable and omits unqualified draft actions', () => {
    render(<TeamConversationView session={{ ...session, qualification: { ...session.qualification, messageStoreAvailable: false, conversationAvailable: false } }} participants={[participant]} messages={[message('history')]} works={[work('running')]} onReply={vi.fn()} onAddress={vi.fn()} onRequestCancel={vi.fn()} onInspectWork={vi.fn()} />);
    expect(screen.getByText('Body')).toBeTruthy();
    expect(screen.queryByRole('button', { name: '回复' })).toBeNull();
    expect(screen.queryByRole('button', { name: '指定接收人' })).toBeNull();
    expect(screen.queryByRole('button', { name: '请求取消' })).toBeNull();
    expect(screen.getByRole('button', { name: '查证状态' })).toBeTruthy();
    expect(screen.queryByRole('textbox')).toBeNull();
  });

  it('does not render unreadable history', () => {
    render(<TeamConversationView session={{ ...session, qualification: { ...session.qualification, historyReadable: false } }} participants={[]} messages={[message('hidden', { content: 'hidden history' })]} works={[]} />);
    expect(screen.queryByText('hidden history')).toBeNull();
    expect(screen.getByText('历史暂不可读取')).toBeTruthy();
  });

  it('allows structured draft references in message-store-only sessions without inventing a model reply', () => {
    const onReply = vi.fn();
    const onAddress = vi.fn();
    const props = { session: { ...session, qualification: { ...session.qualification, conversationAvailable: false } }, participants: [participant], messages: [message('stored')], works: [], onReply, onAddress };
    const { rerender } = render(<TeamConversationView {...props} />);
    fireEvent.click(screen.getByRole('button', { name: '回复' }));
    fireEvent.click(screen.getByRole('button', { name: '指定接收人' }));
    expect(onReply).toHaveBeenCalledExactlyOnceWith({ replyToMessageId: 'stored', topicId: 'topic' });
    expect(onAddress).toHaveBeenCalledExactlyOnceWith({ participantId: 'expert', purpose: 'ADDRESS' });
    expect(screen.getAllByRole('article')).toHaveLength(1);
    expect(screen.queryByText('运行中')).toBeNull();
    rerender(<TeamConversationView {...props} session={{ ...props.session, archivedAt: '2026-11-14T12:00:00Z' }} />);
    expect(screen.getByText('Body')).toBeTruthy();
    expect(screen.queryByRole('button', { name: '回复' })).toBeNull();
    expect(screen.queryByRole('button', { name: '指定接收人' })).toBeNull();
  });

  it('renders only structured recipients with departed and unknown labels, never inferring recipients from body text', () => {
    const { rerender } = render(<TeamMessageList messages={[message('mentions', { content: '@not-a-recipient', mentions: [{ participantId: 'expert', purpose: 'ADDRESS' }, { participantId: 'old-member', purpose: 'ADDRESS' }] })]} participants={[{ ...participant, state: 'LEFT' }, { ...participant, id: 'old-member', sessionId: 'different-session', displayNameSnapshot: 'Wrong session name' }]} />);
    const recipients = screen.getByRole('list', { name: '结构化收件人' });
    expect(within(recipients).getByText('Expert name')).toBeTruthy();
    expect(within(recipients).getByText('expert')).toBeTruthy();
    expect(within(recipients).getByText('已离开')).toBeTruthy();
    expect(within(recipients).getByText('未知参与者')).toBeTruthy();
    expect(within(recipients).getByText('old-member')).toBeTruthy();
    expect(within(recipients).queryByText('Wrong session name')).toBeNull();
    expect(within(recipients).queryByText('@not-a-recipient')).toBeNull();
    expect(within(recipients).queryByRole('button')).toBeNull();
    rerender(<TeamMessageList messages={[message('plain', { content: '@Expert name' })]} participants={[participant]} />);
    expect(screen.queryByRole('list', { name: '结构化收件人' })).toBeNull();
  });

  it('offers cancellation for existing model work in an archived session without host execution qualification', () => {
    const onRequestCancel = vi.fn();
    render(<TeamConversationView session={{ ...session, archivedAt: '2026-11-14T12:00:00Z' }} participants={[]} messages={[message('history')]} works={[work('model-running'), work('finished', { state: 'FINISHED', outcome: 'COMPLETED' }), work('cancelling', { state: 'CANCELLING' }), work('unknown', { state: 'FINISHED', outcome: 'UNKNOWN' })]} cancellationAvailable onRequestCancel={onRequestCancel} />);
    expect(screen.getByText('Body')).toBeTruthy();
    expect(screen.getAllByRole('button', { name: '请求取消' })).toHaveLength(1);
    fireEvent.click(screen.getByRole('button', { name: '请求取消' }));
    expect(onRequestCancel).toHaveBeenCalledExactlyOnceWith('model-running');
  });

  it('requires both explicit cancellation availability and a callback, regardless of execution qualification', () => {
    const props = { session: { ...session, qualification: { ...session.qualification, executionAvailable: true } }, participants: [], messages: [], works: [work('running')] };
    const { rerender } = render(<TeamConversationView {...props} onRequestCancel={vi.fn()} />);
    expect(screen.queryByRole('button', { name: '请求取消' })).toBeNull();
    rerender(<TeamConversationView {...props} cancellationAvailable={false} onRequestCancel={vi.fn()} />);
    expect(screen.queryByRole('button', { name: '请求取消' })).toBeNull();
    rerender(<TeamConversationView {...props} cancellationAvailable />);
    expect(screen.queryByRole('button', { name: '请求取消' })).toBeNull();
  });

  it('keeps a single semantic message stream and responsive single-column structure', () => {
    const { container } = render(<TeamConversationView session={session} participants={[participant]} messages={[message('only')]} works={[]} />);
    expect(screen.getAllByRole('article')).toHaveLength(1);
    expect(container.querySelector('.team-chat-layout > .team-chat-main')).toBeTruthy();
    expect(container.querySelector('.team-chat-layout > aside')).toBeTruthy();
    const css = readFileSync('src/components/team-chat/team-chat.css', 'utf8');
    expect(css).toMatch(/@media \(max-width: 767px\)[\s\S]*grid-template-columns: minmax\(0, 1fr\)/);
    expect(css).toContain('min-height: 44px');
    expect(css).not.toMatch(/#[0-9a-f]{3,8}\b/i);
  });
});
