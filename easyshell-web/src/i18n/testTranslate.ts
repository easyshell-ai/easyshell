import enUS from './locales/en-US.json';
import zhCN from './locales/zh-CN.json';

function resolve(bundle: Record<string, unknown>, key: string): unknown {
  let current: unknown = bundle;
  for (const part of key.split('.')) {
    if (!current || typeof current !== 'object' || !(part in current)) return undefined;
    current = (current as Record<string, unknown>)[part];
  }
  return current;
}

/** Resolves real locale copy in component tests without a second copy table. */
export function translateForTest(
  language: string,
  key: string,
  options: Record<string, unknown> = {},
): string {
  const bundle = (language.startsWith('zh') ? zhCN : enUS) as Record<string, unknown>;
  const value = resolve(bundle, key);
  if (typeof value !== 'string') return key;
  return value.replace(/\{\{\s*([\w]+)\s*\}\}/g, (_match, name: string) => {
    const option = options[name];
    return option == null ? '' : String(option);
  });
}
