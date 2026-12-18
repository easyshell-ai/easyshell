import { beforeEach, describe, expect, it } from 'vitest';
import { getSessionEpoch } from '../api/request';
import { markRecentSession, readRecentSessions } from './recentSessions';

const idsFor = (owner: string) => readRecentSessions(owner).map(entry => entry.id);
const mark = (id: string | null) => markRecentSession('1', id, getSessionEpoch());

describe('recent session browser index', () => {
  beforeEach(() => localStorage.clear());

  it('keeps most recent sessions first without duplicates', () => {
    mark('a');
    mark('b');
    mark('a');
    expect(idsFor('1')).toEqual(['a', 'b']);
  });

  it('ignores legacy entries and stale writes even when a session is shared', () => {
    localStorage.setItem('easyshell-recent-sessions-v1', JSON.stringify([{ id: 'legacy', at: Date.now() }]));
    mark('shared');
    markRecentSession('2', 'shared', getSessionEpoch() - 1);
    expect(idsFor('1')).toEqual(['shared']);
    expect(idsFor('2')).toEqual([]);
    expect(readRecentSessions(null)).toEqual([]);
  });

  it('ignores empty ids and survives malformed storage', () => {
    mark(null);
    mark('');
    expect(idsFor('1')).toEqual([]);
    localStorage.setItem('easyshell-recent-sessions-v2:1', '{broken');
    expect(idsFor('1')).toEqual([]);
  });

  it('caps the index so a long history cannot grow without bound', () => {
    for (let index = 0; index < 40; index++) mark(`session-${index}`);
    const ids = idsFor('1');
    expect(ids).toHaveLength(30);
    expect(ids[0]).toBe('session-39');
    expect(ids).not.toContain('session-9');
  });
});
