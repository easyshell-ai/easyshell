import { describe, expect, it } from 'vitest';
import zhCN from './locales/zh-CN.json';
import enUS from './locales/en-US.json';

const SOURCE_FILES = import.meta.glob('../**/*.{ts,tsx}', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>;
const TEST_FILE = /\.(test|spec)\.(ts|tsx)$/;

function hasKey(bundle: Record<string, unknown>, key: string): boolean {
  let current: unknown = bundle;
  for (const part of key.split('.')) {
    if (!current || typeof current !== 'object' || !(part in current)) return false;
    current = (current as Record<string, unknown>)[part];
  }
  return typeof current === 'string' || Array.isArray(current);
}

function flatKeys(bundle: Record<string, unknown>, prefix = '', out: string[] = []): string[] {
  for (const [key, value] of Object.entries(bundle)) {
    const full = prefix ? `${prefix}.${key}` : key;
    if (value && typeof value === 'object' && !Array.isArray(value)) flatKeys(value as Record<string, unknown>, full, out);
    else out.push(full);
  }
  return out;
}

const STATIC_KEY = /\bt\(\s*(['"])([^'"]+)\1([\s\S]{0,400}?)\)/g;
const CJK = /[\u4e00-\u9fff]/;

describe('i18n static keys', () => {
  it('keeps every static t() key without defaultValue in both bundles', () => {
    expect(Object.keys(SOURCE_FILES).length).toBeGreaterThan(50);
    const missing: string[] = [];
    for (const [file, source] of Object.entries(SOURCE_FILES)) {
      if (TEST_FILE.test(file)) continue;
      for (const match of source.matchAll(STATIC_KEY)) {
        const [, , key, tail] = match;
        if (tail.includes('defaultValue') || key.includes('${')) continue;
        if (!hasKey(zhCN, key) || !hasKey(enUS, key)) {
          missing.push(`${file}: ${key}`);
        }
      }
    }
    expect(missing).toEqual([]);
  });

  it('keeps the two locale bundles in exact key parity', () => {
    const zh = flatKeys(zhCN);
    const en = flatKeys(enUS);
    expect(zh.filter(key => !en.includes(key))).toEqual([]);
    expect(en.filter(key => !zh.includes(key))).toEqual([]);
  });

  it('never falls back to a Chinese defaultValue', () => {
    const offenders: string[] = [];
    for (const [file, source] of Object.entries(SOURCE_FILES)) {
      if (TEST_FILE.test(file)) continue;
      for (const match of source.matchAll(/\bt\(\s*(['"])([^'"]+)\1\s*,\s*\{([\s\S]{0,400}?)\}\s*\)/g)) {
        const fallback = /defaultValue\s*:\s*(['"])((?:\\.|(?!\1).)*)\1/.exec(match[3]);
        if (fallback && CJK.test(fallback[2])) offenders.push(`${file}: ${fallback[2]}`);
      }
      for (const match of source.matchAll(/\bt\(\s*(['"])([^'"]+)\1\s*,\s*(['"])((?:\\.|(?!\3).)*)\3\s*\)/g)) {
        if (CJK.test(match[4])) offenders.push(`${file}: ${match[4]}`);
      }
    }
    expect(offenders).toEqual([]);
  });
});
