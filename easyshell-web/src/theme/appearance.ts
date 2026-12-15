export type ThemeMode = 'light' | 'dark' | 'system';

export const DEFAULT_ACCENT = '#0f766e';
export const ACCENT_PRESETS = [
  { name: 'teal', color: DEFAULT_ACCENT },
  { name: 'blue', color: '#2563eb' },
  { name: 'coral', color: '#a9583e' },
  { name: 'violet', color: '#7c3aed' },
  { name: 'rose', color: '#be185d' },
  { name: 'amber', color: '#a16207' },
  { name: 'idea', color: '#3574f0' },
  { name: 'vscode', color: '#007acc' },
] as const;

/** Opaque HEX only: no CSS functions, URLs, variables or declaration fragments. */
export function normalizeAccent(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const color = value.trim().toLowerCase();
  if (/^#[\da-f]{6}$/.test(color)) return color;
  if (/^#[\da-f]{3}$/.test(color)) return `#${[...color.slice(1)].map(c => c + c).join('')}`;
  return null;
}

function luminance(color: string): number {
  return [1, 3, 5].map(i => parseInt(color.slice(i, i + 2), 16) / 255)
    .map(n => n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4)
    .reduce((sum, n, i) => sum + n * [0.2126, 0.7152, 0.0722][i], 0);
}

/** Derive readable interaction colors while retaining the chosen hue. */
export function readableAccent(color: string, background: string, minContrast = 4.5): string {
  const base = [1, 3, 5].map(i => parseInt(color.slice(i, i + 2), 16));
  const bg = luminance(background);
  const target = bg < 0.2 ? 255 : 0;
  let result = color;
  for (let step = 0; step <= 100; step++) {
    result = `#${base.map(n => Math.round(n + (target - n) * step / 100).toString(16).padStart(2, '0')).join('')}`;
    const fg = luminance(result);
    if ((Math.max(bg, fg) + 0.05) / (Math.min(bg, fg) + 0.05) >= minContrast) break;
  }
  return result;
}

export function accentAlpha(color: string, alpha: number): string {
  return `rgba(${[1, 3, 5].map(i => parseInt(color.slice(i, i + 2), 16)).join(',')},${alpha})`;
}
