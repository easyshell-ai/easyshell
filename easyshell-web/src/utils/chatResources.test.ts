import { describe, expect, it } from 'vitest';
import { composeResourceDraft, hasResourceDirective, splitDraftResources } from './chatResources';

const digest = 'a1'.repeat(32);
const block = `local:Doc_2-A:0000000000000000000:${digest}:99999`;

describe('read-only reference markers', () => {
  it.each([
    ['record', 'ops:1'],
    ['record', 'ops_plan:9007199254740993'],
    ['record', 'security_scan:9999999999999999999'],
    ['block', block],
    ['block', `local:${'a'.repeat(64)}:0:${digest}:1`],
  ])('keeps the exact %s value %s while editing only the visible queue body', (kind, value) => {
    const prefix = `@${kind}:${value} `;
    const draft = splitDraftResources(`${prefix}First line\nSecond line`);
    expect(draft.hasReference).toBe(true);
    expect(draft.referenceConflict).toBe(false);
    expect(Array.from(draft.selected)).toEqual([[kind, value]]);
    expect(draft.body).toBe('First line\nSecond line');
    expect(composeResourceDraft(draft.selected, 'Next question')).toBe(`${prefix}Next question`);
    expect(splitDraftResources(prefix.trim()).body).toBe('');
    expect(composeResourceDraft(draft.selected, '')).toBe(prefix);
  });

  it('preserves indentation and line breaks through resource draft edits', () => {
    const { selected } = splitDraftResources('@record:ops:1');
    for (const body of [' ', '  ', '  \treview\n', '\n  next line\n']) {
      expect(splitDraftResources(composeResourceDraft(selected, body)).body).toBe(body);
    }
  });

  it('skips extra spacing only before another valid marker', () => {
    const draft = splitDraftResources(`@mcp:ext_${'b'.repeat(40)} \t\n @knowledge:kb_team   review\n`);
    expect([...draft.selected.keys()]).toEqual(['mcp', 'knowledge']);
    expect(draft.body).toBe('  review\n');
    for (const token of ['@record:ops:0', '@record:ops:2']) {
      const conflict = splitDraftResources(`@record:ops:1   ${token} review`);
      expect(conflict.referenceConflict).toBe(true);
      expect(conflict.body).toBe(`  ${token} review`);
    }
  });

  it('leaves malformed and non-leading tokens visible', () => {
    for (const token of [
      '@record:ops:0', '@record:ops:01', '@record:ops:-1', '@record:ops:12345678901234567890',
      '@record:other:1', '@record:ops_plan:1x', '@record:security_scan:',
      `@block:local:${'a'.repeat(65)}:0:${digest}:1`, `@block:local:bad/id:1:${digest}:1`,
      `@block:local:id:${'0'.repeat(20)}:${digest}:1`, `@block:local:id:1:${digest.toUpperCase()}:1`,
      `@block:local:id:1:${digest.slice(1)}:1`, `@block:local:id:1:${digest}:0`,
      `@block:local:id:1:${digest}:01`, `@block:local:id:1:${digest}:100000`,
      'Explain @record:ops:24', `Explain @block:${block}`,
    ]) {
      const text = `  ${token} question`;
      const draft = splitDraftResources(text);
      expect(draft.selected.size).toBe(0);
      expect(draft.body).toBe(text);
      expect(hasResourceDirective(text)).toBe(token.startsWith('@'));
    }
  });

  it('rejects stacked references and other resource combinations in either order', () => {
    const record = '@record:ops:1';
    for (const other of [`@block:${block}`, '@record:ops_plan:1', '@knowledge:kb_team',
      `@skill:ext_${'a'.repeat(40)}#check`, `@mcp:ext_${'b'.repeat(40)}`]) {
      expect(splitDraftResources(`${record} ${other} question`).referenceConflict).toBe(true);
      expect(splitDraftResources(`${other} ${record} question`).referenceConflict).toBe(true);
    }
    const resources = `@mcp:ext_${'b'.repeat(40)} @skill:ext_${'a'.repeat(40)}#check @knowledge:kb_team`;
    const draft = splitDraftResources(`${resources} question`);
    expect(draft.referenceConflict).toBe(false);
    expect(composeResourceDraft(draft.selected, 'edited')).toBe(`${resources} edited`);
  });
});
