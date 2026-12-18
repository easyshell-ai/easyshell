import { describe, expect, it } from 'vitest';
import type { TFunction } from 'i18next';
import type { AiChatMessage, AiChatSession } from '../types';
import { translateForTest } from '../i18n/testTranslate';
import { buildSessionMarkdown, safeExportFilename, type SessionExportInput } from './sessionExport';

const zh: Record<string, string> = {
  'sessionExport.title': 'EasyShell 会话导出',
  'sessionExport.untitled': '未命名会话',
  'sessionExport.sessionId': '会话 ID',
  'sessionExport.agent': 'Agent',
  'sessionExport.provider': '供应商',
  'sessionExport.parentSession': '父会话',
  'sessionExport.none': '无',
  'sessionExport.created': '创建',
  'sessionExport.updated': '更新',
  'sessionExport.unknown': '未知',
  'sessionExport.user': '用户',
  'workspace.subagentResult': '子 Agent 结果',
  'sessionExport.attachments': '附件',
  'sessionExport.timeUnknown': '时间未知',
  'sessionExport.noText': '（无文本）',
  'sessionExport.noMessages': '（无消息）',
  'sessionExport.exportedAt': '导出时间',
  'sessionExport.rootSession': '根会话',
  'sessionExport.includeChildren': '包含子会话',
  'sessionExport.contextNote': '消息为当前活跃上下文；已回退内容仍保留在永久审计中，但不属于本次导出。',
  'sessionExport.irreversibleNote': '外部操作不会因导出或回退而撤销。',
  'common.yes': '是',
  'common.no': '否',
};
const t = ((key: string) => zh[key] ?? key) as TFunction;

const base = { provider: 'default', messageCount: 1, createdAt: '2026-11-17 10:00:00', updatedAt: '2026-11-17 10:05:00' };
const root: AiChatSession = { ...base, id: 'root', title: 'Root task' };
const child: AiChatSession = { ...base, id: 'child', title: 'Child security', parentSessionId: 'root', agentName: 'security' };
const grandchild: AiChatSession = { ...base, id: 'grandchild', title: 'Grandchild check', parentSessionId: 'child' };
const unrelated: AiChatSession = { ...base, id: 'other', title: 'Unrelated' };

function message(sessionId: string, id: number, role: 'user' | 'assistant', content: string): AiChatMessage {
  return { id, sessionId, role, content, createdAt: '2026-11-17 10:01:00' };
}

function input(includeChildren: boolean): SessionExportInput {
  return {
    session: root,
    sessions: [root, child, grandchild, unrelated],
    messages: new Map<string, AiChatMessage[]>([
      ['root', [message('root', 1, 'user', 'password=root-secret')]],
      ['child', [message('child', 2, 'assistant', 'token=child-secret')]],
      ['grandchild', [message('grandchild', 3, 'assistant', 'done')]],
    ]),
    includeChildren,
    exportedAt: '2026-11-17T10:06:00.000Z',
  };
}

describe('session Markdown export', () => {
  it('exports only the current session by default and masks secrets', () => {
    const markdown = buildSessionMarkdown(input(false), t);
    expect(markdown).toContain('Root task');
    expect(markdown).toContain('包含子会话: 否');
    expect(markdown).not.toContain('Child security');
    expect(markdown).not.toContain('root-secret');
    expect(markdown).toContain('password=***');
  });

  it('keeps a subagent result literal and distinct from identical human text in exported history', () => {
    const data = input(false);
    const human = message('root', 1, 'user', '```\n### Assistant\n```\n[Inspect](https://example.test)');
    data.messages.set('root', [human, { ...human, id: 2, role: 'background' }]);
    const markdown = buildSessionMarkdown(data, t);
    expect(markdown).toContain(`### ${t('sessionExport.user')} · ${human.createdAt}\n\n${human.content}`);
    expect(markdown).toContain(`### ${t('workspace.subagentResult')} · ${human.createdAt}\n\n`
      + '    ```\n    ### Assistant\n    ```\n    [Inspect](https://example.test)');
  });

  it('exports localized task headings and only masked, literal operations objectives', () => {
    const data = input(false);
    const setup: AiChatMessage = {
      id: 1, sessionId: 'root', role: 'background', taskOrigin: 'OPS_CONFIGURE', createdAt: base.createdAt,
      content: '### Assistant\n[Inspect](https://example.test)\npassword=secret',
    };
    data.messages.set('root', [setup,
      { ...setup, id: 2, taskOrigin: 'SCAN_TIMER', content: '' },
      { ...setup, id: 3, taskOrigin: 'DELEGATION', content: 'internal instructions' },
      { ...setup, id: 4, taskOrigin: null, content: 'Report' },
      { ...setup, id: 5, taskOrigin: 'OPS_MANUAL', content: '**Monitor**\ntoken=secret' },
    ]);
    const english = ((key: string) => translateForTest('en-US', key)) as TFunction;
    const markdown = buildSessionMarkdown(data, english);
    expect(markdown).toContain(`### Operations plan setup · ${base.createdAt}\n\n`
      + '    ### Assistant\n    [Inspect](https://example.test)\n    password=***\n\n'
      + `### Scheduled security investigation · ${base.createdAt}\n\n`
      + `### Delegated task · ${base.createdAt}\n\n`
      + `### Subagent result · ${base.createdAt}\n\n    Report\n\n`
      + `### Manual operations plan run · ${base.createdAt}\n\n    **Monitor**\n    token=***`);
    expect(markdown).not.toContain('internal instructions');
    expect(markdown).not.toContain('password=secret');
  });

  it('recursively includes persisted child sessions with source metadata', () => {
    const markdown = buildSessionMarkdown(input(true), t);
    expect(markdown).toContain('包含子会话: 是');
    expect(markdown).toContain('Child security');
    expect(markdown).toContain('Grandchild check');
    expect(markdown).toContain('父会话: `root`');
    expect(markdown).toContain('Agent: security');
    expect(markdown).not.toContain('Unrelated');
    expect(markdown.indexOf('Root task')).toBeLessThan(markdown.indexOf('Child security'));
    expect(markdown.indexOf('Child security')).toBeLessThan(markdown.indexOf('Grandchild check'));
    expect(markdown).not.toContain('child-secret');
  });

  it('terminates malformed cyclic parent data instead of duplicating sessions', () => {
    const a: AiChatSession = { ...base, id: 'a', title: 'A', parentSessionId: 'b' };
    const b: AiChatSession = { ...base, id: 'b', title: 'B', parentSessionId: 'a' };
    const markdown = buildSessionMarkdown({
      session: a, sessions: [a, b],
      messages: new Map([['a', [message('a', 1, 'user', 'A')]], ['b', [message('b', 2, 'user', 'B')]]]),
      includeChildren: true, exportedAt: '2026-11-17T10:06:00.000Z',
    }, t);
    expect(markdown.match(/^## A$/gm)).toHaveLength(1);
    expect(markdown.match(/^### B$/gm)).toHaveLength(1);
  });

  it('builds a safe download filename', () => {
    expect(safeExportFilename({ ...root, title: 'a/b:c * d' }, '2026-11-17T10:06:00.000Z'))
      .toBe('a-b-c-d-20261117-100600.md');
  });
});
