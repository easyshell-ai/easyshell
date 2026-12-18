import { describe, expect, it } from 'vitest';
import type { AiChatMessage } from '../../../types';
import type { ChatQuestion } from '../../../api/questions';
import type { ApprovalRequest, PendingChatMessage } from './types';
import {
  approvalRequestFromHistory, buildChatTimeline, filterPendingMessages,
  mergeTimelineApprovals, mergeTimelineQuestions, sortChatMessages,
} from './timeline';

function message(id: number, role: AiChatMessage['role'], content: string, createdAt: string): AiChatMessage {
  return { id, sessionId: 'chat', role, content, createdAt };
}

function question(id: string, createdAt: string, state: ChatQuestion['state'] = 'PENDING'): ChatQuestion {
  return {
    id, sessionId: 'chat', question: `question ${id}`, options: ['yes'], multiple: false,
    allowText: true, allowSkip: true, state, version: 1, createdAt, expiresAt: createdAt,
  };
}

function pending(id: number, content: string, submittedAt: number, baselineMessageIds: number[]): PendingChatMessage {
  return {
    id, sessionId: 'chat', role: 'user', content, createdAt: new Date(submittedAt).toISOString(),
    pendingState: 'sending', submittedAt, baselineMessageIds,
  };
}

describe('chronological chat timeline', () => {
  it('preserves the server page boundary within a millisecond and places cards between exact instants', () => {
    const newest = [message(2, 'assistant', 'reply', '2026-11-18T10:00:00.123900Z')];
    const older = [message(80, 'user', 'request', '2026-11-18T10:00:00.123100Z')];
    const prepended = [...older, ...newest];
    expect(sortChatMessages(prepended)).toEqual(prepended);
    const entries = buildChatTimeline({
      messages: prepended,
      pendingQuestions: [question('q', '2026-11-18T10:00:00.123400001Z')],
      approvals: [{ taskId: 'z', description: 'review', status: 'approved', createdAt: '2026-11-18T11:00:00.1234+01:00' }],
      pendingMessages: [pending(-1, 'follow up', 1000, [])],
    });
    expect(entries.map(entry => entry.id)).toEqual(['80', 'z', 'q', '2', '-1']);
    expect(entries[3]).toMatchObject({ kind: 'message', message: newest[0] });
  });

  it('keeps prepended undated rows first, dated cards inline, and an undated card at the tail', () => {
    const dated = message(3, 'assistant', 'newest', '2026-11-18T10:00:00Z');
    const page = [message(51, 'user', 'legacy', ''), dated];
    const older = [message(49, 'user', 'oldest', ''), message(50, 'assistant', 'older', '')];
    const messages = [...older, ...page];
    const entries = buildChatTimeline({ messages,
      pendingQuestions: [question('undated', ''), question('q', '2026-11-18T09:59:59Z')],
      pendingMessages: [pending(-1, 'new turn', 1000, [])],
    });
    expect(entries.map(entry => entry.id)).toEqual(['49', '50', '51', 'q', '3', '-1', 'undated']);
    expect(sortChatMessages(messages)[0]).toBe(older[0]);
    expect(sortChatMessages(messages).slice(older.length)).toEqual(page);
  });

  it('keeps managed order through the card merge and appends local additions in chronological order', () => {
    const managed = [
      { ...message(2, 'assistant', 'inherited', '2026-11-18T10:00:00Z'), contextOrdinal: 1 },
      { ...message(90, 'user', 'source', '2026-11-18T10:01:00Z'), contextOrdinal: 0 },
    ];
    const messages = [message(4, 'assistant', 'reply', '2026-11-18T10:03:00Z'), ...managed,
      message(3, 'user', 'local', '2026-11-18T10:02:00Z')];
    expect(sortChatMessages(messages).map(row => row.id)).toEqual([90, 2, 3, 4]);
    const entries = buildChatTimeline({ messages, pendingQuestions: [question('q', '2026-11-18T10:01:30Z')],
      pendingMessages: [pending(-1, 'new turn', 1000, [])] });
    expect(entries.map(entry => entry.id)).toEqual(['90', '2', 'q', '3', '4', '-1']);
    expect(entries[0]).toMatchObject({ kind: 'message', message: managed[1] });
  });

  it('orders messages, questions and approvals by createdAt then stable id', () => {
    const approvals: ApprovalRequest[] = [
      { taskId: 'task_c', description: 'third', status: 'pending', createdAt: '2026-11-18T10:04:00' },
      { taskId: 'task_a', description: 'first', status: 'pending', createdAt: '2026-11-18T10:00:30' },
    ];
    const entries = buildChatTimeline({
      messages: [
        message(2, 'assistant', 'answer one', '2026-11-18T10:02:00'),
        message(1, 'user', 'question one', '2026-11-18T10:00:00'),
        message(3, 'user', 'question two', '2026-11-18T10:02:00'),
      ],
      pendingQuestions: [question('q_b', '2026-11-18T10:03:00'), question('q_a', '2026-11-18T10:01:00')],
      approvals,
    });

    expect(entries.map(entry => entry.kind)).toEqual([
      'message', 'approval', 'question', 'message', 'message', 'question', 'approval',
    ]);
    expect(entries.map(entry => entry.id)).toEqual([
      '1', 'task_a', 'q_a', '2', '3', 'q_b', 'task_c',
    ]);
  });

  it('keeps a decided question in its original slot and never duplicates it', () => {
    const answered: ChatQuestion = {
      ...question('q_1', '2026-11-18T10:01:00', 'ANSWERED'),
      answerValues: ['yes'],
    };
    const before = buildChatTimeline({
      messages: [message(1, 'user', 'before', '2026-11-18T10:00:00'), message(2, 'assistant', 'after', '2026-11-18T10:02:00')],
      pendingQuestions: [question('q_1', '2026-11-18T10:01:00')],
      questionHistory: [answered],
    });
    expect(before.map(entry => entry.id)).toEqual(['1', 'q_1', '2']);
    expect(before[1]).toMatchObject({ kind: 'question', question: { state: 'PENDING' } });

    const after = buildChatTimeline({
      messages: [message(1, 'user', 'before', '2026-11-18T10:00:00'), message(2, 'assistant', 'after', '2026-11-18T10:02:00')],
      pendingQuestions: [],
      questionHistory: [answered],
    });
    expect(after.map(entry => entry.id)).toEqual(['1', 'q_1', '2']);
    expect(after[1]).toMatchObject({ kind: 'question', question: { state: 'ANSWERED' } });
  });

  it('deduplicates approval history by taskId and prefers a terminal state', () => {
    const pending: ApprovalRequest[] = [
      { taskId: 'task_a', description: 'run once', status: 'pending', createdAt: '2026-11-18T10:00:00' },
      { taskId: 'task_b', description: 'expired one', status: 'expired', createdAt: '2026-11-18T10:03:00' },
    ];
    const merged = mergeTimelineApprovals(pending, [
      { taskId: 'task_a', name: 'run once', state: 'SUCCESS', approvalStatus: 'approved', createdAt: '2026-11-18T10:00:00' },
      { taskId: 'task_b', name: 'expired one', state: 'CANCELLED', approvalStatus: 'expired', createdAt: '2026-11-18T10:03:00' },
      { taskId: 'task_c', name: 'never needed approval', state: 'SUCCESS', approvalStatus: null, createdAt: '2026-11-18T10:04:00' },
    ]);

    expect(merged.map(approval => [approval.taskId, approval.status])).toEqual([
      ['task_a', 'approved'], ['task_b', 'expired'],
    ]);
    expect(merged[0].canConfirm).toBe(false);
    expect(merged[0].description).toBe('run once');
  });

  it('maps only approval-related history rows into timeline cards', () => {
    expect(approvalRequestFromHistory({
      taskId: 'task_a', name: 'pending', state: 'PENDING_CONFIRMATION', approvalStatus: 'pending',
    })).toMatchObject({ taskId: 'task_a', status: 'pending' });
    expect(approvalRequestFromHistory({
      taskId: 'task_b', state: 'PENDING_CONFIRMATION', approvalStatus: null,
    })).toMatchObject({ status: 'pending' });
    expect(approvalRequestFromHistory({
      taskId: 'task_c', state: 'SUCCESS', approvalStatus: null,
    })).toBeNull();
    expect(approvalRequestFromHistory({
      taskId: 'task_d', state: 'CANCELLED', approvalStatus: 'rejected',
    })).toMatchObject({ status: 'rejected' });
  });

  it('drops stale fork records that predate this conversation', () => {
    const entries = buildChatTimeline({
      messages: [
        message(1, 'user', 'current user', '2026-11-18T10:00:00'),
        message(2, 'assistant', 'current answer', '2026-11-18T10:02:00'),
      ],
      questionHistory: [
        question('q_old', '2026-11-18T08:00:00', 'ANSWERED'),
        question('q_current', '2026-11-18T10:01:00', 'ANSWERED'),
      ],
      approvalHistory: [
        { taskId: 'task_old', state: 'SUCCESS', approvalStatus: 'approved', createdAt: '2026-11-18T08:00:00' },
        { taskId: 'task_current', state: 'SUCCESS', approvalStatus: 'approved', createdAt: '2026-11-18T10:01:00' },
      ],
    });

    expect(entries.map(entry => entry.id)).toEqual(['1', 'q_current', 'task_current', '2']);
  });

  it('keeps a receipt anchored to this transcript despite a historical timestamp offset', () => {
    const entries = buildChatTimeline({
      messages: [
        message(1, 'user', 'request', '2026-12-09T06:06:12Z'),
        message(2, 'assistant', 'answer', '2026-12-09T06:07:24Z'),
      ],
      approvalHistory: [{
        taskId: 'task_a', state: 'SUCCESS', approvalStatus: 'approved',
        assistantMessageId: 2, createdAt: '2026-12-09T05:07:24Z',
      }],
    });
    expect(entries).toContainEqual(expect.objectContaining({ kind: 'approval', id: 'task_a' }));
  });

  it('collapses answered and pending copies of one question', () => {
    expect(mergeTimelineQuestions(
      [question('q_1', '2026-11-18T10:00:00')],
      [question('q_1', '2026-11-18T10:00:00', 'SKIPPED')],
    )).toHaveLength(1);
  });
});

describe('optimistic outgoing messages', () => {
  it('disappears once a persisted row after the submission waterline exists', () => {
    const optimistic = pending(-1, 'send now', 1000, [5]);
    expect(filterPendingMessages([optimistic], [
      message(5, 'user', 'send now', '2026-11-18T09:00:00'),
    ])).toEqual([optimistic]);
    expect(filterPendingMessages([optimistic], [
      message(5, 'user', 'send now', '2026-11-18T09:00:00'),
      message(8, 'user', 'send now', '2026-11-18T10:00:00'),
    ])).toEqual([]);
  });

  it('matches identical texts one-to-one instead of collapsing both', () => {
    const first = pending(-1, 'same text', 1000, [5]);
    const second = pending(-2, 'same text', 2000, [5]);
    const persisted = [message(8, 'user', 'same text', '2026-11-18T10:00:00')];

    expect(filterPendingMessages([first, second], persisted)).toEqual([second]);
    expect(filterPendingMessages([first, second], [
      ...persisted, message(9, 'user', 'same text', '2026-11-18T10:01:00'),
    ])).toEqual([]);
  });

  it('renders a synthetic user turn in its submission slot until the real row arrives', () => {
    const optimistic = pending(-1, 'send now', Date.parse('2026-11-18T10:01:30Z'), [1, 2]);
    const before = buildChatTimeline({
      messages: [
        message(1, 'user', 'prior user', '2026-11-18T10:00:00Z'),
        message(2, 'assistant', 'prior answer', '2026-11-18T10:01:00Z'),
      ],
      pendingMessages: [optimistic],
    });
    expect(before.map(entry => entry.id)).toEqual(['1', '2', '-1']);

    const after = buildChatTimeline({
      messages: [
        message(1, 'user', 'prior user', '2026-11-18T10:00:00Z'),
        message(2, 'assistant', 'prior answer', '2026-11-18T10:01:00Z'),
        message(3, 'user', 'send now', '2026-11-18T10:01:31Z'),
      ],
      pendingMessages: [optimistic],
    });
    expect(after.map(entry => entry.id)).toEqual(['1', '2', '3']);
  });

  it('never sorts a pending send-now message above persisted server rows under timezone skew', () => {
    const skewedPending = pending(-1, 'urgent follow up', Date.parse('2026-11-23T12:45:00.000Z'), [1, 2]);
    const entries = buildChatTimeline({
      messages: [
        message(1, 'user', 'first prompt', '2026-11-23T21:40:00'),
        message(2, 'assistant', 'first reply', '2026-11-23T21:42:00'),
      ],
      pendingMessages: [skewedPending],
    });
    expect(entries.map(entry => entry.id)).toEqual(['1', '2', '-1']);
  });
});

describe('sortChatMessages', () => {
  it('normalizes server order by createdAt then id without touching equal legacy rows', () => {
    expect(sortChatMessages([
      message(3, 'user', 'third', '2026-11-18T10:02:00'),
      message(2, 'assistant', 'second', '2026-11-18T10:01:00'),
      message(1, 'user', 'first', '2026-11-18T10:01:00'),
    ]).map(item => item.id)).toEqual([1, 2, 3]);

    expect(sortChatMessages([
      message(2, 'assistant', 'legacy second', ''),
      message(1, 'user', 'legacy first', ''),
    ]).map(item => item.id)).toEqual([2, 1]);
  });
});
