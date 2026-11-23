import { describe, expect, it } from 'vitest';
import { loadLocale } from '../../i18n/localeResources';

function read(locale: Record<string, unknown>, path: string): unknown {
  let current: unknown = locale;
  for (const segment of path.split('.')) {
    if (typeof current !== 'object' || current === null) return undefined;
    current = (current as Record<string, unknown>)[segment];
  }
  return current;
}

describe('security copy', () => {
  it('names verification as a script flow and removes the old fixed-version wording', async () => {
    const zh = await loadLocale('zh-CN');
    const en = await loadLocale('en-US');

    expect(read(zh, 'security.detail.scripts.newVersion')).toBe('添加验证脚本');
    expect(read(zh, 'security.detail.scripts.flowAdd')).toBe('添加验证脚本');
    expect(read(zh, 'security.detail.scripts.flowPreview')).toBe('预览并确认');
    expect(read(zh, 'security.detail.scripts.flowExecute')).toBe('执行验证');
    expect(read(zh, 'security.detail.scripts.readOnlyNote')).toContain('只读');
    expect(JSON.stringify(zh)).not.toContain('新建固定版本');

    expect(read(en, 'security.detail.scripts.newVersion')).toBe('Add verification script');
    expect(read(en, 'security.detail.scripts.flowPreview')).toBe('Preview and confirm');
    expect(read(en, 'security.detail.scripts.readOnlyNote')).toContain('read-only');
  });

  it('explains that investigation starts without choosing a session', async () => {
    const zh = await loadLocale('zh-CN');
    const en = await loadLocale('en-US');

    expect(read(zh, 'security.scan.autoSessionNote')).toContain('自动创建');
    expect(read(en, 'security.scan.autoSessionNote')).toContain('created on submit');
    expect(read(zh, 'security.scan.sessionPlaceholder')).toBeUndefined();
    expect(read(en, 'security.scan.sessionPlaceholder')).toBeUndefined();
  });
});
