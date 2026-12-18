export type ThemeMode = 'light' | 'dark' | 'system';

export const THEME_PRESETS = {
  opencode: {
    name: 'OpenCode', accent: '#a9583e',
    canvas: '#faf9f5', soft: '#f5f0e8', fillStrong: '#efe9de',
    ink: '#141413', body: '#3d3d3a', muted: '#6c6a64',
    hairline: '#e6dfd8', hairlineSoft: '#ebe6df',
    dark: '#181715', darkSoft: '#1f1e1b', darkElevated: '#252320', darkFill: '#3d3d3a',
    darkBorder: '#484641', darkSplit: '#35332f', darkText: '#faf9f5', darkBody: '#e6dfd8', darkMuted: '#a09d96',
  },
  vscode: {
    name: 'VS Code', accent: '#007acc',
    canvas: '#f8f8f8', soft: '#f3f3f3', fillStrong: '#e8e8e8',
    ink: '#1f1f1f', body: '#3b3b3b', muted: '#616161',
    hairline: '#cecece', hairlineSoft: '#e5e5e5',
    dark: '#181818', darkSoft: '#1f1f1f', darkElevated: '#252526', darkFill: '#37373d',
    darkBorder: '#454545', darkSplit: '#333333', darkText: '#f0f0f0', darkBody: '#cccccc', darkMuted: '#a6a6a6',
  },
  idea: {
    name: 'IntelliJ IDEA', accent: '#3574f0',
    canvas: '#f7f8fa', soft: '#f0f2f5', fillStrong: '#e6e9ef',
    ink: '#1e1f22', body: '#393b40', muted: '#626772',
    hairline: '#c9ccd6', hairlineSoft: '#dfe1e5',
    dark: '#1e1f22', darkSoft: '#2b2d30', darkElevated: '#303236', darkFill: '#393b40',
    darkBorder: '#50535a', darkSplit: '#414348', darkText: '#f0f1f2', darkBody: '#d3d5db', darkMuted: '#afb1b8',
  },
} as const;
export type ThemePreset = keyof typeof THEME_PRESETS;
export const DEFAULT_PRESET: ThemePreset = 'opencode';
export const DEFAULT_ACCENT = THEME_PRESETS[DEFAULT_PRESET].accent;
export const isThemePreset = (value: unknown): value is ThemePreset =>
  typeof value === 'string' && Object.hasOwn(THEME_PRESETS, value);

export const ACCENT_PRESETS = [
  { name: 'coral', color: DEFAULT_ACCENT },
  { name: 'blue', color: '#2563eb' },
  { name: 'teal', color: '#0f766e' },
  { name: 'violet', color: '#7c3aed' },
  { name: 'rose', color: '#be185d' },
  { name: 'amber', color: '#a16207' },
  { name: 'idea', color: THEME_PRESETS.idea.accent },
  { name: 'vscode', color: THEME_PRESETS.vscode.accent },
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
