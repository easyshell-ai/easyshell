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
  return typeof current === 'string';
}

const STATIC_KEY = /\bt\(\s*(['"])([^'"]+)\1([\s\S]{0,400}?)\)/g;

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
});
