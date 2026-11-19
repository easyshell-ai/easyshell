import { describe, expect, it } from 'vitest';
import { formatTaskLogLines } from './taskLog';

describe('formatTaskLogLines', () => {
  it('keeps every line of a batched websocket frame', () => {
    expect(formatTaskLogLines('abcdef123456', 'one\ntwo\nthree')).toEqual([
      '[abcdef12] one',
      '[abcdef12] two',
      '[abcdef12] three',
    ]);
  });

  it('handles missing job ids and empty payloads', () => {
    expect(formatTaskLogLines(undefined, 'line')).toEqual(['[unknown] line']);
    expect(formatTaskLogLines('abcdef12', undefined)).toEqual(['[abcdef12] ']);
  });
});
