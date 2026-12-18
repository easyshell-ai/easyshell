import { describe, expect, it } from 'vitest';
import { loadLocale, SUPPORTED_LANGUAGES } from '../../i18n/localeResources';

function read(locale: Record<string, unknown>, path: string): unknown {
  let current: unknown = locale;
  for (const segment of path.split('.')) {
    if (typeof current !== 'object' || current === null) return undefined;
    current = (current as Record<string, unknown>)[segment];
  }
  return current;
}

describe('security copy', () => {
  it.each(SUPPORTED_LANGUAGES)('has localized progress and expiry labels for $code', async ({ code }) => {
    const locale = await loadLocale(code);
    for (const kind of ['TASK_EVIDENCE', 'AI_RECORD', 'HOST_TASK']) {
      expect(read(locale, `security.invest.progress.${kind}`)).toContain('{{summary}}');
    }
    for (const kind of ['QUESTION', 'RISK_CONFIRMATION', 'PLAN_CONFIRMATION', 'REPEATED_CALL', 'OTHER']) {
      expect(read(locale, `security.invest.progress.${kind}`)).toMatch(/\S/);
    }
    const expiry = read(locale, 'security.invest.progress.withExpiry');
    expect(expiry).toContain('{{reason}}');
    expect(expiry).toContain('{{time}}');
  });

  it('names verification as a script flow and removes the old fixed-version wording', async () => {
    const zh = await loadLocale('zh-CN');
    const en = await loadLocale('en-US');

    expect(read(zh, 'security.detail.scripts.newVersion')).toBe('添加验证脚本');
    expect(read(zh, 'security.detail.scripts.flowAdd')).toBe('添加验证脚本');
    expect(read(zh, 'security.detail.scripts.flowPreview')).toBe('预览并确认');
    expect(read(zh, 'security.detail.scripts.flowExecute')).toBe('执行验证');
    expect(read(zh, 'security.detail.scripts.readOnlyNote')).toContain('平台风控');
    expect(JSON.stringify(zh)).not.toContain('新建固定版本');

    expect(read(en, 'security.detail.scripts.newVersion')).toBe('Add verification script');
    expect(read(en, 'security.detail.scripts.flowPreview')).toBe('Preview and confirm');
    expect(read(en, 'security.detail.scripts.readOnlyNote')).toContain('risk gate');

    // Never promise unenforced read-only sandboxes for host shell scripts (§5.1)
    const zhSec = JSON.stringify(read(zh, 'security'));
    const enSec = JSON.stringify(read(en, 'security'));
    expect(zhSec).not.toMatch(/以只读方式运行|不会修改服务器|是只读\s*Shell/i);
    expect(enSec).not.toMatch(/runs read-only|read-only shell script|never modifies the server/i);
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
