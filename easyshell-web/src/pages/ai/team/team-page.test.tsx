import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import TeamPage from './index';
import type { TeamMessage, TeamParticipant, TeamSession, TeamTopic } from '../../../types/aiTeam';
import { getResourceAgent } from '../../../api/resourceAgent';

const calls = vi.hoisted(() => ({ send: vi.fn(), create: vi.fn(), inspect: vi.fn(), cancel: vi.fn(), refresh: vi.fn(), view: vi.fn() }));
const fixture = vi.hoisted(() => ({ busy: false }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (_key: string, options: { defaultValue: string }) => options.defaultValue }) }));
vi.mock('../../../api/request', () => ({ subscribeSessionEpoch: () => () => {} }));
vi.mock('../../../api/resourceAgent', () => ({ getResourceAgent: vi.fn() }));
vi.mock('../../../components/team-chat', () => ({ TeamConversationView: (props: { cancellationAvailable: boolean; onReply?: (target: { replyToMessageId: string; topicId: string }) => void }) => {
  calls.view(props);
  return <button onClick={() => props.onReply?.({ replyToMessageId: 'm', topicId: 't' })}>引用真实消息</button>;
} }));
const session: TeamSession = { id: 's', title: 'Team', mode: 'GROUP', resourceAgentId: null, coordinatorParticipantId: null, revision: '1', archivedAt: null,
  qualification: { historyReadable: true, conversationAvailable: true, messageStoreAvailable: true, executionAvailable: false, reason: '' } };
const topic: TeamTopic = { id: 't', sessionId: 's', title: 'Topic', revision: '9007199254740993', state: 'OPEN', coordinatorParticipantId: null };
const participants = [
  { id: 'active', sessionId: 's', state: 'ACTIVE', displayNameSnapshot: '真实成员' },
  { id: 'left', sessionId: 's', state: 'LEFT', displayNameSnapshot: '已离开成员' },
  { id: 'foreign', sessionId: 'other', state: 'ACTIVE', displayNameSnapshot: '其他会话成员' },
] as TeamParticipant[];
vi.mock('./useTeamPage', () => ({ useTeamPage: (id: string | null) => ({
  epoch: 1, session: id ? session : null, topics: id ? [topic] : [], participants,
  messages: [{ id: 'm', sessionId: 's' }] as TeamMessage[], works: [], reception: null,
  busy: fixture.busy, loading: false, paused: false, error: '', ...calls,
}) }));
beforeEach(() => { vi.clearAllMocks(); fixture.busy = false; });
afterEach(cleanup);
describe('team composer', () => {
  it('labels the topic combobox exactly without including option text in its accessible name', () => {
    render(<MemoryRouter initialEntries={['/ai/team?session=s']}><TeamPage /></MemoryRouter>);
    const select = screen.getByRole('combobox', { name: /^话题$/ }) as HTMLSelectElement;
    expect(screen.getByLabelText('话题', { exact: true })).toBe(select);
    expect(select.value).toBe('t');
    const label = document.querySelector(`label[for="${select.id}"]`);
    expect(label?.textContent).toBe('话题');
    expect(select.getAttribute('aria-labelledby')).toBe(label?.id);
    expect(screen.getByRole('option', { name: 'Topic · OPEN' })).toBeTruthy();
  });
  it('sends text with only picked ACTIVE ADDRESS and a same-session reply, preserving revision', () => {
    render(<MemoryRouter initialEntries={['/ai/team?session=s']}><TeamPage /></MemoryRouter>);
    expect(calls.view.mock.calls.at(-1)?.[0].cancellationAvailable).toBe(true);
    fireEvent.click(screen.getByText('@ 指定接收人'));
    expect(screen.queryByText('@已离开成员')).toBeNull();
    expect(screen.queryByText('@其他会话成员')).toBeNull();
    fireEvent.click(screen.getByText('@真实成员'));
    fireEvent.click(screen.getByText('引用真实消息'));
    fireEvent.change(screen.getByLabelText('消息正文'), { target: { value: '请检查' } });
    fireEvent.click(screen.getByText('发送'));
    expect(calls.send).toHaveBeenCalledExactlyOnceWith({
      topicId: 't', content: '请检查', expectedTopicRevision: '9007199254740993',
      mentions: [{ participantId: 'active', purpose: 'ADDRESS' }], replyToMessageId: 'm',
    });
  });
  it('requires an explicit title before creation and never creates on route load', () => {
    render(<MemoryRouter initialEntries={['/ai/team']}><TeamPage /></MemoryRouter>);
    expect(calls.create).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('会话标题'), { target: { value: '新团队' } });
    fireEvent.click(screen.getByText('创建群组会话'));
    expect(calls.create).toHaveBeenCalledExactlyOnceWith('新团队');
  });
  it('shows an unknown budget before creation when no server mode is available', () => {
    render(<MemoryRouter initialEntries={['/ai/team']}><TeamPage /></MemoryRouter>);
    expect(screen.getByText('预算模式：服务端尚未报告，无法确定费用约束。')).toBeTruthy();
    expect(screen.queryByText('预算模式：严格预留')).toBeNull();
    expect(calls.create).not.toHaveBeenCalled();
  });
  it('discloses a returned actual-usage mode before resource group creation without another confirmation', async () => {
    vi.mocked(getResourceAgent).mockResolvedValue({ code: 200, message: '', data: { id: 'opaque', displayName: '真实资源', qualification: { resourceState: 'ACTIVE', reason: 'READ_ONLY_AVAILABLE', budgetMode: 'ACTUAL_USAGE' } } } as never);
    render(<MemoryRouter initialEntries={['/ai/team?resourceAgentId=opaque']}><TeamPage /></MemoryRouter>);
    await screen.findByText('预算模式：实际用量');
    expect(screen.getByRole('alert').textContent).toContain('最终费用事前未知');
    expect(calls.create).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('会话标题'), { target: { value: '实际用量团队' } });
    fireEvent.click(screen.getByText('创建群组会话'));
    expect(calls.create).toHaveBeenCalledExactlyOnceWith('实际用量团队');
    expect(screen.queryByRole('dialog')).toBeNull();
  });
  it('loads resource identity before creating and does not claim direct conversation is group qualification', async () => {
    vi.mocked(getResourceAgent).mockResolvedValue({ code: 200, message: '', data: { id: 'opaque', displayName: '真实资源', qualification: { resourceState: 'ACTIVE', reason: 'READ_ONLY_AVAILABLE', conversationAvailable: false } } } as never);
    render(<MemoryRouter initialEntries={['/ai/team?resourceAgentId=opaque&from=office']}><TeamPage /></MemoryRouter>);
    fireEvent.change(screen.getByLabelText('会话标题'), { target: { value: '资源群' } });
    expect((screen.getByText('创建群组会话') as HTMLButtonElement).disabled).toBe(true);
    await screen.findByText('绑定资源: 真实资源');
    expect(screen.getByText('群组资格由服务端在创建时核验。')).toBeTruthy();
    fireEvent.click(screen.getByText('创建群组会话'));
    expect(calls.create).toHaveBeenCalledWith('资源群');
  });
  it('fails closed on invalid or mismatched resource identity and ignores query for existing sessions', async () => {
    vi.mocked(getResourceAgent).mockResolvedValue({ code: 200, message: '', data: { id: 'other' } } as never);
    const view = render(<MemoryRouter initialEntries={['/ai/team?resourceAgentId=opaque']}><TeamPage /></MemoryRouter>);
    await screen.findByText('无法验证资源，请返回办公室重试。');
    fireEvent.change(screen.getByLabelText('会话标题'), { target: { value: '资源群' } });
    expect((screen.getByText('创建群组会话') as HTMLButtonElement).disabled).toBe(true);
    view.unmount();
    vi.mocked(getResourceAgent).mockClear();
    render(<MemoryRouter initialEntries={['/ai/team?session=s&resourceAgentId=forged']}><TeamPage /></MemoryRouter>);
    await waitFor(() => expect(getResourceAgent).not.toHaveBeenCalled());
    expect(screen.getByRole('combobox', { name: /^话题$/ })).toBeTruthy();
  });
});
