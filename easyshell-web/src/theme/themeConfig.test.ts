import { describe, expect, it } from 'vitest';
import { theme } from 'antd';
import { darkTheme, lightTheme, themeByMode } from './themeConfig';
import { SEMANTIC } from './semantics';
import { ACCENT_PRESETS, normalizeAccent, THEME_PRESETS, type ThemePreset } from './appearance';

function rgb(color: string): number[] {
  if (color.startsWith('#')) return [1, 3, 5].map((i) => parseInt(color.slice(i, i + 2), 16));
  return color.match(/[\d.]+/g)!.map(Number);
}
function composite(color: string, background: string): number[] {
  const [r, g, b, a = 1] = rgb(color);
  const base = rgb(background);
  return [r, g, b].map((v, i) => v * a + base[i] * (1 - a));
}
function contrast(foreground: string, background: string, surface: string): number {
  const luminance = (channels: number[]) => channels.map((v) => {
    const n = v / 255;
    return n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4;
  }).reduce((sum, v, i) => sum + v * [0.2126, 0.7152, 0.0722][i], 0);
  const a = luminance(rgb(foreground));
  const b = luminance(composite(background, surface));
  return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
}

describe.each([['light', lightTheme], ['dark', darkTheme]] as const)('%s workspace theme', (mode, config) => {
  const token = theme.getDesignToken(config);
  it('retains a single CSS variable namespace and the matching mode', () => {
    expect(config.cssVar).toEqual({ key: 'es', prefix: 'es' });
    expect(themeByMode(mode === 'dark')).toBe(config);
    expect(token.colorBgLayout).toBe(mode === 'dark' ? '#181715' : '#faf9f5');
    expect(token.colorPrimary).toBe('#a9583e');
  });
  it('removes the old purple palette from component overrides as well as seeds', () => {
    expect(JSON.stringify(config)).not.toMatch(/5e6ad2|828fff|94,106,210|1c1e30|252948/i);
    const c = config.components!;
    expect(c.Tabs!.inkBarColor).toBe(token.colorPrimaryText);
    expect(c.Select!.optionSelectedColor).toBe(token.colorPrimaryText);
    expect(c.Menu!.itemSelectedColor).toBe(token.colorPrimaryText);
  });
  it('keeps normal text, links, placeholders, CTA labels and tooltip text AA readable', () => {
    for (const fg of [token.colorText, token.colorTextSecondary, token.colorTextTertiary, token.colorTextPlaceholder, token.colorLink]) {
      for (const bg of [token.colorBgLayout, token.colorBgContainer, token.colorBgElevated]) {
        expect(contrast(fg, bg, bg), `${fg} on ${bg}`).toBeGreaterThanOrEqual(4.5);
      }
    }
    for (const bg of [token.colorPrimary, token.colorPrimaryHover, token.colorPrimaryActive]) {
      expect(contrast(token.colorTextLightSolid, bg, token.colorBgContainer)).toBeGreaterThanOrEqual(4.5);
    }
    const tooltip = config.components!.Tooltip!;
    expect(contrast(tooltip.colorTextLightSolid!, tooltip.colorBgSpotlight!, token.colorBgContainer)).toBeGreaterThanOrEqual(4.5);
  });
  it('keeps status/risk labels readable on the page and overlay surfaces', () => {
    for (const [key, value] of Object.entries(SEMANTIC)) {
      for (const surface of [token.colorBgContainer, token.colorBgElevated]) {
        expect(contrast(value[mode].text, value[mode].bg, surface), key).toBeGreaterThanOrEqual(4.5);
      }
    }
    for (const name of ['Success', 'Warning', 'Error', 'Info'] as const) {
      expect(contrast(token[`color${name}Text`], token[`color${name}Bg`], token.colorBgContainer), name).toBeGreaterThanOrEqual(4.5);
    }
    for (const surface of [token.colorBgContainer, token.colorBgElevated]) {
      for (const bg of [token.colorPrimaryBg, token.colorPrimaryBgHover]) {
        expect(contrast(token.colorPrimaryText, bg, surface), 'selected/hover').toBeGreaterThanOrEqual(4.5);
      }
    }
  });
});

describe.each(Object.keys(THEME_PRESETS) as ThemePreset[])('%s custom accents', preset => {
  it.each([...ACCENT_PRESETS.map(preset => preset.color), '#ffffff', '#000000', '#ffff00', '#00ffff'])('derives readable tokens for %s in both modes', color => {
    for (const dark of [false, true]) {
      const config = themeByMode(dark, color, preset);
      const token = theme.getDesignToken(config);
      expect(contrast('#ffffff', token.colorPrimary, token.colorBgContainer)).toBeGreaterThanOrEqual(4.5);
      expect(contrast(token.colorLink, token.colorBgContainer, token.colorBgContainer)).toBeGreaterThanOrEqual(4.5);
      for (const surface of [token.colorBgContainer, token.colorBgElevated, token.colorBgLayout]) {
        expect(contrast(token.colorPrimaryText, token.colorPrimaryBgHover, surface)).toBeGreaterThanOrEqual(4.5);
        expect(contrast(token.colorTextPlaceholder, surface, surface)).toBeGreaterThanOrEqual(4.5);
        for (const name of ['Success', 'Warning', 'Error', 'Info'] as const) {
          expect(contrast(token[`color${name}Text`], token[`color${name}Bg`], surface), name).toBeGreaterThanOrEqual(4.5);
        }
      }
      expect(config.components!.Tabs!.inkBarColor).toBe(token.colorPrimaryText);
      expect(config.components!.Menu!.itemSelectedColor).toBe(token.colorPrimaryText);
      expect(token.colorErrorText).toBe(theme.getDesignToken(themeByMode(dark)).colorErrorText);
    }
  });
});

describe('custom input', () => {
  it.each(['red', 'var(--accent)', '#12345678', 'url(https://example.com)', '#123; color:red', ''])('rejects unsafe or unsupported color %s', color => {
    expect(normalizeAccent(color)).toBeNull();
    expect(themeByMode(false, color)).toBe(lightTheme);
  });
});
