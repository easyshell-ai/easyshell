/**
 * Layout dimensions and density presets (frontend-redesign-design-v3.md §4.10.4 and §4.10.2).
 *
 * 1. Keep these dimensions aligned with Layout, Menu, and global spacing tokens in
 *    src/theme/themeConfig.ts. index.css uses Ant Design's --es-layout-*, --es-menu-*,
 *    and --es-padding-* variables. Update both sources together; layoutConstants.test.ts
 *    checks their alignment.
 * 2. Apply compact density through a nested ConfigProvider. Ant Design 6 defines
 *    component tokens on the component's own root class, so an ancestor CSS selector
 *    cannot replace them.
 * 3. Keep this file limited to dimensions and token names. Colors come from src/theme/.
 */

import type { ThemeConfig } from 'antd';

/* Application frame dimensions (§4.10.4) */

/** The resizable context pane is separate from the fixed mode rail. */
export const SIDEBAR_WIDTH = 248;
/** Collapsed sidebar: 56 px instead of 80 px. Match Menu.collapsedWidth and override the Sider default explicitly. */
export const SIDEBAR_COLLAPSED_WIDTH = 56;
/** Header: 52 px instead of 64 px, matching Layout.headerHeight. */
export const HEADER_HEIGHT = 52;
/** Content padding: 20 px instead of 24 px, matching paddingContentHorizontalLG. */
export const CONTENT_PADDING = 20;
/** Limit the content to 1600 px and center it, leaving the canvas visible on wider viewports. */
export const CONTENT_MAX_WIDTH = 1600;
/** The shared drawer contains both the mode rail and the context pane. */
export const MOBILE_DRAWER_WIDTH = 360;
/** Header icon buttons: 28×28 px instead of 34×34 px, using controlHeightSM (§4.10.2). */
export const ICON_BUTTON_SIZE = 28;

/* Page shell (§4.10.3) */

/** Spacing between the title and actions. */
export const PAGE_HEADER_GAP = 12;
/** Spacing between the title, filters, and content. */
export const PAGE_SECTION_GAP = 16;

/* Default and compact density (§4.10.2) */

type DensityTheme = Pick<ThemeConfig, 'token' | 'components'>;

/**
 * The default column records the active tokens from §3.8.4 for tests.
 * Only compact introduces new values, applied to the compact filter region by a nested ConfigProvider.
 */
export const DENSITY: Record<'default' | 'compact', DensityTheme> = {
  default: {
    token: {
      controlHeight: 32,
      controlHeightSM: 28,
      fontSize: 14,
      paddingContentHorizontalLG: 20,
    },
    components: {
      Table: { cellPaddingBlock: 8, cellPaddingInline: 12, cellFontSize: 13 },
      Menu: { itemHeight: 32 },
    },
  },
  compact: {
    token: {
      controlHeight: 28,
      controlHeightSM: 24,
      fontSize: 13,
      paddingContentHorizontalLG: 16,
    },
    components: {
      Table: { cellPaddingBlock: 4, cellPaddingInline: 8, cellFontSize: 12 },
      Menu: { itemHeight: 30 },
    },
  },
};

/** Registry of Ant Design CSS variable names used by the aliases in index.css. */
export const CSS_VAR = {
  headerHeight: '--es-layout-header-height',
  contentPadding: '--es-padding-content-horizontal-lg',
  menuCollapsedWidth: '--es-menu-collapsed-width',
} as const;
