import type { ThemeConfig } from 'antd';
import { theme } from 'antd';
import { accentAlpha, DEFAULT_ACCENT, normalizeAccent, readableAccent } from './appearance';

/** Single source for the site's Ant Design and --es-* tokens. */
const FONT_SANS = "Inter, -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, 'Noto Sans', 'Noto Sans CJK SC', 'Noto Sans CJK TC', 'Noto Sans CJK JP', 'Noto Sans CJK KR', 'PingFang SC', 'PingFang TC', 'Hiragino Sans', 'Yu Gothic UI', 'Apple SD Gothic Neo', 'Malgun Gothic', 'Microsoft YaHei', 'Microsoft JhengHei', sans-serif";
const FONT_MONO = "'JetBrains Mono', ui-monospace, 'SF Mono', SFMono-Regular, Menlo, Monaco, Consolas, 'Noto Sans Mono CJK SC', monospace";

const palette = {
  canvas: '#faf9f5', soft: '#f5f0e8', card: '#efe9de', creamStrong: '#e8e0d2',
  ink: '#141413', body: '#3d3d3a', strong: '#252523', muted: '#6c6a64',
  hairline: '#e6dfd8', hairlineSoft: '#ebe6df',
  dark: '#181715', darkSoft: '#1f1e1b', darkElevated: '#252320', darkMuted: '#a09d96',
  coral: '#cc785c', coralActive: '#a9583e', white: '#ffffff',
  teal: '#5db8a6', amber: '#e8a55a', green: '#5db872', red: '#c64545',
  // Use accessible semantic text colors; a light-theme brand status dot is not suitable as body text on a light surface.
  successText: '#007d48', warningText: '#8c4708', errorText: '#a20000', infoText: '#0761d1',
  errorOnDark: '#ff8484',
} as const;

function createTheme(isDark: boolean, accentColor = DEFAULT_ACCENT): ThemeConfig {
  const p = palette;
  // Three surface levels: canvas, container, and overlay. In light mode the last two are 2.8 L* units lighter than the canvas,
  // so cards, tables, inputs, and dialogs gain separation without relying on one-pixel borders.
  const surface = isDark ? p.darkSoft : p.white;
  const elevated = isDark ? p.darkElevated : p.white;
  const canvas = isDark ? p.dark : p.canvas;
  const fill = isDark ? p.darkElevated : p.soft;
  const fillStrong = isDark ? p.body : p.card;
  const text = isDark ? p.canvas : p.ink;
  const secondary = isDark ? p.hairline : p.body;
  const muted = isDark ? p.darkMuted : p.muted;
  const border = isDark ? p.body : p.hairline;
  const split = isDark ? p.strong : p.hairlineSoft;
  const custom = accentColor !== DEFAULT_ACCENT;
  const primary = custom ? readableAccent(accentColor, p.white) : p.coralActive;
  const accent = custom ? readableAccent(accentColor, surface) : isDark ? p.coral : p.coralActive;
  // Coral overlays reduce contrast in dark mode. Light surfaces can use 7% and 10%; keep the dark values within the AA contrast budget.
  const selected = custom
    ? accentAlpha(accentColor, isDark ? 0.03 : 0.07)
    : isDark ? 'rgba(204,120,92,0.03)' : 'rgba(204,120,92,0.07)';
  const selectedHover = custom
    ? accentAlpha(accentColor, isDark ? 0.04 : 0.10)
    : isDark ? 'rgba(204,120,92,0.04)' : 'rgba(204,120,92,0.10)';
  const success = isDark ? p.green : p.successText;
  const warning = isDark ? p.amber : p.warningText;
  const error = isDark ? p.red : p.errorText;
  const info = isDark ? p.teal : p.infoText;

  return {
    // darkAlgorithm darkens the seed brand and link colors again. Set the final interactive colors so links retain AA contrast.
    algorithm: (seed) => ({
      ...(isDark ? theme.darkAlgorithm(seed) : theme.defaultAlgorithm(seed)),
      colorPrimary: primary, colorLink: accent, colorInfo: info,
      colorSuccess: success, colorWarning: warning, colorError: error,
    }),
    cssVar: { key: 'es', prefix: 'es' },
    token: {
      colorPrimary: primary, colorPrimaryHover: primary, colorPrimaryActive: primary,
      colorPrimaryBorder: accent, colorPrimaryBg: selected, colorPrimaryBgHover: selectedHover,
      colorPrimaryText: accent, colorPrimaryTextHover: accent,
      colorInfo: info, colorSuccess: success, colorWarning: warning, colorError: error,
      colorSuccessBg: isDark ? 'rgba(93,184,114,0.15)' : 'rgba(0,125,72,0.06)',
      colorSuccessBorder: isDark ? 'rgba(93,184,114,0.30)' : 'rgba(0,125,72,0.24)',
      colorSuccessText: success, colorSuccessTextHover: success,
      colorWarningBg: isDark ? 'rgba(232,165,90,0.15)' : 'rgba(140,71,8,0.06)',
      colorWarningBorder: isDark ? 'rgba(232,165,90,0.30)' : 'rgba(140,71,8,0.24)',
      colorWarningText: warning, colorWarningTextHover: warning,
      colorErrorBg: isDark ? 'rgba(198,69,69,0.15)' : 'rgba(162,0,0,0.06)',
      colorErrorBorder: isDark ? 'rgba(198,69,69,0.30)' : 'rgba(162,0,0,0.22)',
      colorErrorText: isDark ? p.errorOnDark : error, colorErrorTextHover: isDark ? p.errorOnDark : error,
      colorInfoBg: isDark ? 'rgba(93,184,166,0.15)' : 'rgba(7,97,209,0.05)',
      colorInfoBorder: isDark ? 'rgba(93,184,166,0.30)' : 'rgba(7,97,209,0.22)',
      colorInfoText: info, colorInfoTextHover: info,
      colorLink: accent, colorLinkHover: accent, colorLinkActive: accent,
      colorHighlight: error, colorIcon: muted, colorIconHover: text,
      colorTextBase: text, colorBgBase: canvas,
      colorBgLayout: canvas, colorBgContainer: surface, colorBgElevated: elevated,
      colorBgSpotlight: p.darkElevated,
      colorBgMask: isDark ? 'rgba(20,20,19,0.72)' : 'rgba(20,20,19,0.45)',
      colorBgContainerDisabled: fill,
      colorText: text, colorTextSecondary: secondary, colorTextTertiary: muted,
      colorTextQuaternary: muted, colorTextDisabled: muted, colorTextPlaceholder: muted,
      colorTextHeading: text, colorTextLabel: secondary, colorTextDescription: muted,
      colorTextLightSolid: p.white,
      colorBorder: border, colorBorderSecondary: split, colorSplit: split, colorBorderDisabled: split,
      colorFill: fillStrong, colorFillSecondary: fill, colorFillTertiary: fill,
      colorFillQuaternary: fill, colorFillAlter: fill, colorFillContent: fill,
      colorFillContentHover: fillStrong, colorBgTextHover: fill, colorBgTextActive: fillStrong,
      fontFamily: FONT_SANS, fontFamilyCode: FONT_MONO,
      fontSize: 14, fontSizeSM: 13, fontSizeLG: 16, fontSizeXL: 20,
      fontSizeHeading1: 28, fontSizeHeading2: 24, fontSizeHeading3: 20,
      fontSizeHeading4: 18, fontSizeHeading5: 16, fontSizeIcon: 14,
      lineHeight: 1.55, lineHeightSM: 1.43, lineHeightLG: 1.55,
      lineHeightHeading1: 1.25, lineHeightHeading2: 1.3, lineHeightHeading3: 1.33,
      lineHeightHeading4: 1.4, lineHeightHeading5: 1.5,
      borderRadius: 8, borderRadiusSM: 6, borderRadiusLG: 12, borderRadiusXS: 4,
      lineWidth: 1, lineWidthBold: 1, controlHeight: 32, controlHeightSM: 28, controlHeightLG: 40,
      sizeUnit: 4, sizeStep: 4, sizePopupArrow: 16,
      padding: 12, paddingSM: 12, paddingMD: 16, paddingLG: 16, paddingXL: 24,
      paddingXS: 8, paddingXXS: 4, paddingContentHorizontalLG: 20, paddingContentVerticalLG: 16,
      margin: 16, marginSM: 12, marginLG: 24, marginXL: 32, marginXS: 8, marginXXS: 4,
      motionUnit: 0.1, motionBase: 0, motionDurationFast: '0.1s',
      motionDurationMid: '0.2s', motionDurationSlow: '0.3s',
      zIndexBase: 0, zIndexPopupBase: 1000, opacityLoading: 0.6, wireframe: false,
    },
    components: {
      Layout: {
        headerBg: canvas, bodyBg: canvas,
        siderBg: isDark ? p.darkSoft : p.soft, lightSiderBg: isDark ? p.darkSoft : p.soft,
        headerHeight: 52, headerPadding: '0 20px', triggerBg: fill, triggerColor: muted,
        zeroTriggerWidth: 40, zeroTriggerHeight: 52,
      },
      Menu: {
        itemBg: 'transparent', subMenuItemBg: 'transparent', popupBg: elevated,
        itemSelectedBg: selected, itemHoverBg: fill, itemColor: secondary,
        itemHoverColor: text, itemSelectedColor: accent, groupTitleColor: muted,
        darkItemBg: canvas, darkSubMenuItemBg: canvas, darkPopupBg: elevated,
        darkItemSelectedBg: selected, darkItemHoverBg: fill, darkItemColor: secondary,
        darkItemHoverColor: text, darkItemSelectedColor: accent, darkGroupTitleColor: muted,
        itemHeight: 32, itemMarginInline: 8, itemMarginBlock: 1,
        itemBorderRadius: 8, subMenuItemBorderRadius: 8, itemPaddingInline: 10,
        iconSize: 14, iconMarginInlineEnd: 8, groupTitleFontSize: 12,
        groupTitleLineHeight: '16px', collapsedWidth: 56, collapsedIconSize: 18,
        activeBarWidth: 2, activeBarHeight: 18, activeBarBorderWidth: 0,
      },
      Card: {
        colorBgContainer: surface, headerBg: 'transparent', headerFontSize: 14,
        headerFontSizeSM: 13, headerHeight: 40, headerHeightSM: 36,
        headerPadding: 16, headerPaddingSM: 12, bodyPadding: 16, bodyPaddingSM: 12,
        borderRadiusLG: 12, actionsBg: fill, extraColor: muted, tabsMarginBottom: 12,
      },
      Table: {
        colorBgContainer: surface, headerBg: fill, headerColor: muted,
        headerSplitColor: 'transparent', headerBorderRadius: 12, borderColor: split,
        rowHoverBg: fill, rowSelectedBg: selected, rowSelectedHoverBg: selectedHover,
        rowExpandedBg: fill, footerBg: fill, headerSortActiveBg: fillStrong, bodySortBg: fill,
        cellPaddingBlock: 8, cellPaddingInline: 12, cellPaddingBlockMD: 8,
        cellPaddingInlineMD: 12, cellPaddingBlockSM: 4, cellPaddingInlineSM: 8,
        cellFontSize: 13, cellFontSizeMD: 13, cellFontSizeSM: 12,
        filterDropdownBg: elevated, expandIconBg: fill, stickyScrollBarBg: border,
      },
      Button: {
        colorBgContainer: surface, defaultBg: surface, defaultColor: secondary,
        defaultBorderColor: border, defaultHoverBg: fill, defaultHoverColor: text,
        defaultHoverBorderColor: muted, defaultActiveBg: fillStrong,
        defaultActiveColor: text, defaultActiveBorderColor: accent,
        defaultShadow: 'none', primaryShadow: 'none', dangerShadow: 'none',
        primaryColor: p.white, dangerColor: p.white, textHoverBg: fill,
        contentFontSize: 14, contentFontSizeSM: 13, contentFontSizeLG: 16,
        onlyIconSize: 16, onlyIconSizeSM: 14, onlyIconSizeLG: 18,
        paddingInline: 12, paddingInlineSM: 10, paddingInlineLG: 16, fontWeight: 500,
      },
      Input: {
        colorBgContainer: surface, activeBg: surface, hoverBg: surface,
        activeBorderColor: accent, hoverBorderColor: muted, addonBg: fill,
        activeShadow: `0 0 0 3px ${custom ? accentAlpha(accentColor, 0.15) : 'rgba(204,120,92,0.15)'}`, paddingBlock: 5, paddingInline: 11,
      },
      Select: {
        colorBgContainer: surface, selectorBg: surface, optionSelectedBg: selected,
        optionSelectedColor: accent, optionSelectedFontWeight: 500, optionActiveBg: fill,
        multipleItemBg: fill, hoverBorderColor: muted, activeBorderColor: accent,
      },
      Tag: { defaultBg: fill, defaultColor: secondary, solidTextColor: p.white },
      Modal: {
        contentBg: elevated, headerBg: elevated, titleColor: text,
        titleFontSize: 16, titleLineHeight: 1.5, footerBg: 'transparent',
      },
      Drawer: { colorBgElevated: elevated, footerPaddingBlock: 12, footerPaddingInline: 20 },
      Tabs: {
        cardBg: surface, itemColor: muted, itemHoverColor: secondary,
        itemSelectedColor: accent, itemActiveColor: accent, inkBarColor: accent,
        titleFontSize: 14, titleFontSizeSM: 13, titleFontSizeLG: 16,
        horizontalItemPadding: '12px 0', horizontalItemGutter: 24,
        cardHeight: 36, cardHeightSM: 30, cardHeightLG: 44, cardPadding: '0 12px', cardGutter: 4,
      },
      Segmented: {
        trackBg: isDark ? p.dark : p.soft, itemColor: muted, itemHoverBg: fillStrong, itemHoverColor: secondary,
        itemSelectedBg: isDark ? p.strong : p.white, itemSelectedColor: text, trackPadding: 3,
      },
      Form: {
        labelColor: secondary, labelFontSize: 13, labelHeight: 24, itemMarginBottom: 14,
        verticalLabelPadding: '0 0 4px', verticalLabelMargin: 0, labelRequiredMarkColor: error,
      },
      Descriptions: {
        labelBg: fill, labelColor: muted, contentColor: text, titleColor: text,
        itemPaddingBottom: 8, itemPaddingEnd: 12,
      },
      Progress: { defaultColor: accent, remainingColor: fillStrong, lineBorderRadius: 4, circleTextColor: text },
      Alert: { defaultPadding: '12px 16px', withDescriptionPadding: 16, containerBorderRadius: 12 },
      Statistic: { contentFontSize: 24, titleFontSize: 13, colorTextDescription: muted },
      Pagination: {
        itemBg: 'transparent', itemActiveBg: selected, itemActiveColor: accent,
        itemSize: 32, itemSizeSM: 28, itemInputBg: surface,
      },
      Breadcrumb: {
        itemColor: muted, lastItemColor: text, linkColor: muted, linkHoverColor: accent,
        separatorColor: muted, separatorMargin: 8, iconFontSize: 13,
      },
      Badge: { statusSize: 6 },
      Notification: { width: 360, progressBg: accent },
      Skeleton: { gradientFromColor: fill, gradientToColor: fillStrong, titleHeight: 16, blockRadius: 6, paragraphLiHeight: 12 },
      Tooltip: { colorBgSpotlight: p.darkElevated, colorTextLightSolid: p.canvas, maxWidth: 250 },
      Divider: { colorSplit: split },
      Steps: { colorBgContainer: surface, navArrowColor: muted },
      Timeline: { itemPaddingBottom: 16, tailColor: split, dotBg: elevated },
      List: { itemPadding: '10px 12px', itemPaddingSM: '6px 10px', itemPaddingLG: '14px 16px', headerBg: fill },
    },
  };
}

export const darkTheme = createTheme(true);
export const lightTheme = createTheme(false);
export const themeByMode = (isDark: boolean, accentColor = DEFAULT_ACCENT): ThemeConfig => {
  const accent = normalizeAccent(accentColor) ?? DEFAULT_ACCENT;
  return accent === DEFAULT_ACCENT ? (isDark ? darkTheme : lightTheme) : createTheme(isDark, accent);
};
