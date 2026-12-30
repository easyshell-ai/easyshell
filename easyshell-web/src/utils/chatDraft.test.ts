import { afterEach, expect, it, vi } from 'vitest';
import { clearChatDrafts, consumeChatDraft, pendingChatDraft, readChatDraft, writeChatDraft } from './chatDraft';

afterEach(() => {
  vi.restoreAllMocks();
  sessionStorage.clear();
  clearChatDrafts();
});

it('keeps each account and conversation in one tab-local record, including a distinct new chat', () => {
  localStorage.setItem('easyshell.chat.draft', 'unidentified');
  localStorage.setItem('easyshell.chat.draft-revision', crypto.randomUUID());
  expect(readChatDraft('1', null)).toBeNull();
  writeChatDraft('1', null, '  new  ');
  writeChatDraft('1', 'null', 'session');
  writeChatDraft('2', null, 'other account');
  expect(sessionStorage.length).toBe(3);
  expect(readChatDraft('1', null)?.value).toBe('  new  ');
  expect(readChatDraft('1', 'null')?.value).toBe('session');
  expect(readChatDraft('2', null)?.value).toBe('other account');
  expect(readChatDraft('2', 'null')).toBeNull();
  expect(localStorage.getItem('easyshell.chat.draft')).toBe('unidentified');
  sessionStorage.setItem('unrelated', 'keep');
  clearChatDrafts();
  expect(sessionStorage.length).toBe(1);
  expect(sessionStorage.getItem('unrelated')).toBe('keep');
  expect(localStorage.getItem('easyshell.chat.draft')).toBeNull();
});

it('never pairs a previous value with a new revision if a write fails, or consumes a later identical edit', () => {
  writeChatDraft('1', 'a', 'same');
  const first = readChatDraft('1', 'a')!;
  vi.spyOn(Storage.prototype, 'setItem').mockImplementationOnce(() => { throw new Error('quota'); });
  expect(writeChatDraft('1', 'a', 'replacement')).toBe(false);
  expect(JSON.parse(sessionStorage.getItem(sessionStorage.key(0)!)!)).toMatchObject({ value: 'same', revision: first.revision });
  expect(readChatDraft('1', 'a')?.value).toBe('replacement');
  writeChatDraft('1', 'a', 'same');
  const second = readChatDraft('1', 'a')!;
  expect(second.revision).not.toBe(first.revision);
  consumeChatDraft('1', 'a', first.revision);
  expect(readChatDraft('1', 'a')).toEqual(second);
  consumeChatDraft('1', 'a', second.revision);
  expect(readChatDraft('1', 'a')).toBeNull();
});

it('rejects malformed, misfiled or inaccessible records', () => {
  writeChatDraft('1', 'a', 'private');
  const key = sessionStorage.key(0)!;
  const record = JSON.parse(sessionStorage.getItem(key)!);
  for (const patch of [{ accountId: '2' }, { sessionId: null }, { value: 123 }, { revision: 'invalid' }]) {
    sessionStorage.setItem(key, JSON.stringify({ ...record, ...patch }));
    expect(readChatDraft('1', 'a')).toBeNull();
  }
  sessionStorage.setItem(key, '{');
  expect(readChatDraft('1', 'a')).toBeNull();
  vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw new Error('disabled'); });
  expect(readChatDraft('1', 'a')).toBeNull();
  expect(pendingChatDraft()).toBeNull();
});

it('locates only the originally requested composer of a current ordinary submission', () => {
  const marker = { accountId: '1', generation: 'current', key: crypto.randomUUID(), draftRevision: crypto.randomUUID(),
    sessionId: 'assigned', runId: 'run' };
  sessionStorage.setItem('easyshell-chat-submission', JSON.stringify(marker));
  expect(pendingChatDraft()).toBeNull();
  sessionStorage.setItem('easyshell-chat-submission-generation', marker.generation);
  expect(pendingChatDraft()).toEqual({ accountId: '1', sessionId: null, revision: marker.draftRevision });
  sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({ ...marker, requestedSessionId: 'original' }));
  expect(pendingChatDraft()?.sessionId).toBe('original');
});
