import { describe, expect, it } from 'vitest';
import ts from 'typescript';
import { classificationGuideFor } from './classificationGuide';
import { loadLocale, SUPPORTED_LANGUAGES } from './localeResources';
import { operationErrorLabels } from './operationErrorLabels';
import { createInstance } from 'i18next';
import { visibleError } from './visibleError';

const LOCALES: Record<string, Record<string, unknown>> = Object.fromEntries(
  await Promise.all(SUPPORTED_LANGUAGES.map(async ({ code }) => [code, await loadLocale(code)] as const)),
);
const CJK_LOCALES = new Set(['zh-CN', 'zh-TW']);
const CJK = /[\u4e00-\u9fff]/;
const CJK_ALLOWED_KEYS = new Set([
  'header.switch_to_zh',
  'aiConfig.channel.dingtalkStreamTip1',
  'aiConfig.channel.dingtalkStreamTip2',
]);

const SOURCE_FILES = import.meta.glob('../**/*.{ts,tsx}', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>;
const TEST_FILE = /\.(test|spec)\.(ts|tsx)$/;
const TRANSLATION_FILES = new Set([
  './aiInventoryCapabilities.ts',
  './classificationGuide.ts',
  './inventoryAppearance.ts',
  './inventoryAudit.ts',
  './inventoryBatchExperience.ts',
  './inventoryDetailExperience.ts',
  './inventoryListExperience.ts',
  './inventoryTableExperience.ts',
  './monitorRules.ts',
  './planRules.ts',
  './scheduleCalendar.ts',
  './scheduledRuns.ts',
  './localeResources.ts',
]);

function hasKey(bundle: Record<string, unknown>, key: string): boolean {
  let current: unknown = bundle;
  for (const part of key.split('.')) {
    if (!current || typeof current !== 'object' || !(part in current)) return false;
    current = (current as Record<string, unknown>)[part];
  }
  return typeof current === 'string' || Array.isArray(current);
}

function flatEntries(bundle: Record<string, unknown>, prefix = '', out = new Map<string, string | string[]>()): Map<string, string | string[]> {
  for (const [key, value] of Object.entries(bundle)) {
    const full = prefix ? `${prefix}.${key}` : key;
    if (value && typeof value === 'object' && !Array.isArray(value)) flatEntries(value as Record<string, unknown>, full, out);
    else if (typeof value === 'string') out.set(full, value);
    else if (Array.isArray(value)) out.set(full, value.map(item => String(item)));
  }
  return out;
}

function placeholders(value: string): string[] {
  return [...value.matchAll(/\{\{\s*[^}]+\s*\}\}/g)].map(match => match[0].replace(/\s+/g, ''));
}

const STATIC_KEY = /\bt\(\s*(['"])([^'"]+)\1([\s\S]{0,400}?)\)/g;

describe('i18n bundles', () => {
  it('renders a recovered failure in the active language and falls back locally for unknown codes', async () => {
    const ui = createInstance();
    await ui.init({ lng: 'en-US', fallbackLng: false, resources: {
      'en-US': { translation: LOCALES['en-US'] }, 'zh-CN': { translation: LOCALES['zh-CN'] },
    } });
    const render = (code: string) => visibleError(ui.t, '', ui.t('common.requestFailed'), code);
    const english = render('MODEL_STREAM_TIMEOUT');
    expect(english).toBe(ui.t('errors.MODEL_STREAM_TIMEOUT'));
    await ui.changeLanguage('zh-CN');
    expect(render('MODEL_STREAM_TIMEOUT')).toBe(ui.t('errors.MODEL_STREAM_TIMEOUT'));
    expect(render('MODEL_STREAM_TIMEOUT')).not.toBe(english);
    expect(render('FUTURE_MODEL_ERROR')).toBe(ui.t('common.requestFailed'));
  });

  const en = flatEntries(LOCALES['en-US']);
  const enKeys = [...en.keys()].sort();
  const localeEntries = Object.fromEntries(Object.entries(LOCALES).map(([locale, bundle]) => [locale, flatEntries(bundle)]));

  it('keeps all ten locales in exact key parity with en-US', () => {
    for (const [locale, entries] of Object.entries(localeEntries)) {
      const keys = [...entries.keys()].sort();
      expect(keys.filter(key => !enKeys.includes(key)), `${locale} extra keys`).toEqual([]);
      expect(enKeys.filter(key => !keys.includes(key)), `${locale} missing keys`).toEqual([]);
    }
  });

  it('loads a localized rule-cluster chat starter in each supported locale', async () => {
    const starters = await Promise.all(SUPPORTED_LANGUAGES.map(async ({ code }) => {
      const guide = (await loadLocale(code)).classificationGuide;
      expect(guide).toEqual(classificationGuideFor(code));
      return (guide as ReturnType<typeof classificationGuideFor>).chatStarter;
    }));
    expect(new Set(starters).size).toBe(SUPPORTED_LANGUAGES.length);
  });

  it('keeps every static t() key in every locale without a defaultValue fallback', () => {
    expect(Object.keys(SOURCE_FILES).length).toBeGreaterThan(50);
    const missing: string[] = [];
    for (const [file, source] of Object.entries(SOURCE_FILES)) {
      if (TEST_FILE.test(file)) continue;
      for (const match of source.matchAll(STATIC_KEY)) {
        const [, , key, tail] = match;
        if (tail.includes('defaultValue') || key.includes('${')) continue;
        for (const [locale, bundle] of Object.entries(LOCALES)) {
          if (!hasKey(bundle, key)) missing.push(`${locale} ${file}: ${key}`);
        }
      }
    }
    expect(missing).toEqual([]);
  });

  it('localizes all operation error labels and notification variants', () => {
    const keys = [...new Set(Object.values(operationErrorLabels)),
      ...['approval', 'question', 'startFailed', 'interrupted', 'repairUnknown', 'repairVerified', 'repairUnverified', 'repairFailed']
        .map(event => `notifications.operations.${event}`)];
    for (const [locale, bundle] of Object.entries(LOCALES)) {
      expect(keys.filter(key => !hasKey(bundle, key)), locale).toEqual([]);
    }
  });

  it('keeps nav.group structured and the office surface complete', () => {
    for (const [locale, bundle] of Object.entries(LOCALES)) {
      const nav = bundle.nav as Record<string, unknown>;
      expect(nav.group, `${locale} nav.group`).toBeTypeOf('object');
      expect(Array.isArray(nav.group), `${locale} nav.group array`).toBe(false);
      const office = bundle.office as Record<string, unknown>;
      expect(Object.keys(office).length, `${locale} office keys`).toBeGreaterThanOrEqual(251);
    }
  });

  it('never leaves an empty translation value', () => {
    const empty: string[] = [];
    for (const [locale, entries] of Object.entries(localeEntries)) {
      for (const [key, value] of entries) {
        const values = Array.isArray(value) ? value : [value];
        if (values.some(item => !item.trim())) empty.push(`${locale} ${key}`);
      }
    }
    expect(empty).toEqual([]);
  });

  it('localizes host removal, session controls and operation history instead of copying English', () => {
    const translatedKeys = [...en.keys()].filter(key => key.startsWith('hostLifecycle.delete.')
      || key.startsWith('host.history.') || key.startsWith('host.provisionStates.')
      || ['host.attemptHistory', 'host.attemptHistoryFailed', 'hostLifecycle.actions.deleteHost',
        'hostLifecycle.menu', 'hostLifecycle.menuAria', 'hostLifecycle.common.cancel',
        'hostLifecycle.hostAction.force', 'hostLifecycle.manualInstall.button',
        'hostLifecycle.manualInstall.pendingTitle', 'hostLifecycle.manualInstall.cancel',
        'hostLifecycle.manualInstall.cancelConfirm', 'hostLifecycle.operations.REBIND',
        'hostLifecycle.status.WAITING', 'hostLifecycle.status.EXPIRED', 'hostLifecycle.status.CANCELLED',
        'status.provision.uninstalling', 'status.provision.uninstalled',
        'status.provision.uninstallFailed'].includes(key));
    for (const [locale, entries] of Object.entries(localeEntries)) {
      if (locale === 'en-US') continue;
      for (const key of translatedKeys) {
        expect(entries.get(key), `${locale}: ${key}`).not.toEqual(en.get(key));
      }
    }
  });

  it('keeps placeholders identical for every key', () => {
    const mismatches: string[] = [];
    for (const [key, enValue] of en) {
      const expected = (Array.isArray(enValue) ? enValue : [enValue]).flatMap(placeholders).sort();
      for (const [locale, entries] of Object.entries(localeEntries)) {
        const value = entries.get(key);
        if (!value) continue;
        const actual = (Array.isArray(value) ? value : [value]).flatMap(placeholders).sort();
        if (expected.join('|') !== actual.join('|')) mismatches.push(`${locale} ${key}: ${expected.join(',')} !== ${actual.join(',')}`);
      }
    }
    expect(mismatches).toEqual([]);
  });

  it('rejects machine-translation corruption and truncation markers', () => {
    const offenders: string[] = [];
    const zh = flatEntries(LOCALES['zh-CN']);
    const hasLetters = (value: string) => /[\p{L}\p{N}]/u.test(value);
    for (const [locale, entries] of Object.entries(localeEntries)) {
      for (const [key, value] of entries) {
        const texts = Array.isArray(value) ? value : [value];
        const enValue = en.get(key);
        const enText = Array.isArray(enValue) ? enValue.join(' ') : enValue || '';
        const zhValue = zh.get(key);
        const zhText = Array.isArray(zhValue) ? zhValue.join(' ') : zhValue || '';
        const sourceHasLetters = hasLetters(enText) || hasLetters(zhText);
        for (const text of texts) {
          if (sourceHasLetters && /^[\s\p{P}\p{S}]+$/u.test(text)) offenders.push(`${locale} ${key}: punctuation only`);
          if (/QZPH|ZXPH/.test(text)) offenders.push(`${locale} ${key}: mask leakage`);
          if (/(..{1,17}?)\1{3,}/.test(text)) offenders.push(`${locale} ${key}: repeated fragment`);
          if (/(?:\.\s*){4,}/.test(text)) offenders.push(`${locale} ${key}: dot noise`);
          if (/\s*\([A-Z]\)\s*$/.test(text)) offenders.push(`${locale} ${key}: shortcut tail`);
          if (/^&\s/.test(text)) offenders.push(`${locale} ${key}: leading ampersand`);
          if (enText.length > 80 && text === enText.slice(0, 80)) offenders.push(`${locale} ${key}: 80-char truncation`);
        }
      }
    }
    expect(offenders).toEqual([]);
  });

  it('never leaves Chinese UI copy in a non-Chinese locale', () => {
    const offenders: string[] = [];
    for (const [locale, entries] of Object.entries(localeEntries)) {
      if (CJK_LOCALES.has(locale) || locale === 'ja-JP') continue;
      for (const [key, value] of entries) {
        if (CJK_ALLOWED_KEYS.has(key)) continue;
        const text = Array.isArray(value) ? value.join(' ') : value;
        if (CJK.test(text)) offenders.push(`${locale} ${key}: ${text.slice(0, 80)}`);
      }
    }
    expect(offenders).toEqual([]);
  });
});

describe('i18n source hygiene', () => {
  it('has no isZh branch or officeMessages table in production code', () => {
    const offenders: string[] = [];
    for (const [file, source] of Object.entries(SOURCE_FILES)) {
      if (TEST_FILE.test(file)) continue;
      if (/\bisZh\b/.test(source)) offenders.push(`${file}: isZh`);
      if (/\bofficeMessages\b/.test(source)) offenders.push(`${file}: officeMessages`);
    }
    expect(offenders).toEqual([]);
  });

  it('has no hardcoded CJK string literals or JSX text in production code', () => {
    const offenders: string[] = [];
    for (const [file, source] of Object.entries(SOURCE_FILES)) {
      // Vite expresses files in this i18n directory as ./..., not ../i18n/....
      if (TEST_FILE.test(file) || TRANSLATION_FILES.has(file)) continue;
      const kind = file.endsWith('x') ? ts.ScriptKind.TSX : ts.ScriptKind.TS;
      const sf = ts.createSourceFile(file, source, ts.ScriptTarget.Latest, true, kind);
      const record = (node: ts.Node, text: string) => {
        if (!CJK.test(text)) return;
        const { line } = sf.getLineAndCharacterOfPosition(node.getStart(sf));
        offenders.push(`${file}:${line + 1}: ${text.replace(/\s+/g, ' ').slice(0, 100)}`);
      };
      const visit = (node: ts.Node) => {
        if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) record(node, node.text);
        else if (ts.isJsxText(node)) record(node, node.text.trim());
        else if (ts.isTemplateExpression(node)) record(node, node.getText(sf));
        ts.forEachChild(node, visit);
      };
      visit(sf);
    }
    expect(offenders).toEqual([]);
  });

  it('never uses a literal defaultValue table', () => {
    const offenders: string[] = [];
    for (const [file, source] of Object.entries(SOURCE_FILES)) {
      if (TEST_FILE.test(file)) continue;
      for (const match of source.matchAll(/defaultValue\s*:\s*(['"])((?:\\.|(?!\1).)*)\1/g)) {
        offenders.push(`${file}: ${match[2]}`);
      }
    }
    expect(offenders).toEqual([]);
  });
});
