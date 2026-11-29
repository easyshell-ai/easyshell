import { beforeEach, describe, expect, it } from 'vitest';
import { markRecentSession, readRecentSessionIds } from './recentSessions';

describe('recent session browser index', () => {
  beforeEach(() => localStorage.clear());

  it('keeps most recent sessions first without duplicates', () => {
    markRecentSession('a');
    markRecentSession('b');
    markRecentSession('a');
    expect(readRecentSessionIds()).toEqual(['a', 'b']);
  });

  it('ignores empty ids and survives malformed storage', () => {
    markRecentSession(null);
    markRecentSession('');
    expect(readRecentSessionIds()).toEqual([]);
    localStorage.setItem('easyshell-recent-sessions-v1', '{broken');
    expect(readRecentSessionIds()).toEqual([]);
  });

  it('caps the index so a long history cannot grow without bound', () => {
    for (let index = 0; index < 40; index++) markRecentSession(`session-${index}`);
    const ids = readRecentSessionIds();
    expect(ids).toHaveLength(30);
    expect(ids[0]).toBe('session-39');
    expect(ids).not.toContain('session-9');
  });
});
