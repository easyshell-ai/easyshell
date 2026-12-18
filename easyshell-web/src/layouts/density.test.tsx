import { afterEach, describe, it, expect, beforeAll } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import { ConfigProvider, Table } from 'antd';
import DensityScope from './density';
import {
  DENSITY,
  SIDEBAR_WIDTH,
  SIDEBAR_COLLAPSED_WIDTH,
  HEADER_HEIGHT,
  CONTENT_PADDING,
  CONTENT_MAX_WIDTH,
  MOBILE_DRAWER_WIDTH,
  ICON_BUTTON_SIZE,
} from './layoutConstants';
import { darkTheme } from '../theme/themeConfig';

afterEach(cleanup);

/**
 * Stub matchMedia once before the suite. Ant Design's responsive Row and Col
 * subscribe on mount, and jsdom does not provide the API.
 */
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }),
  });
});

/**
 * Verify the shared layout dimensions and density configuration (§4.10.4 and §4.10.2).
 * Numeric constants and tokens must change together. Compact density must change the
 * --es-* variables emitted by Ant Design, proving the nested ConfigProvider applies
 * the component token overrides.
 *
 * Wrap the test with a darkTheme ConfigProvider. The outer provider sets cssVar's
 * prefix and key; without it, Ant Design emits its default --ant-* variables.
 */
const withAppTheme = (ui: React.ReactNode) => (
  <ConfigProvider theme={darkTheme}>{ui}</ConfigProvider>
);

const injectedVars = (): string =>
  Array.from(document.querySelectorAll('style'))
    .map((s) => s.textContent ?? '')
    .join('\n');

describe('布局框架常量', () => {
  it('keeps the context pane, mode rail and drawer aligned', () => {
    expect(SIDEBAR_WIDTH).toBe(248);
    expect(SIDEBAR_COLLAPSED_WIDTH).toBe(56);
    expect(HEADER_HEIGHT).toBe(52);
    expect(CONTENT_PADDING).toBe(20);
    expect(CONTENT_MAX_WIDTH).toBe(1600);
    expect(MOBILE_DRAWER_WIDTH).toBe(360);
    expect(ICON_BUTTON_SIZE).toBe(28);
  });

  it('default 密度档与 §3.8.4 实配一致（8/12/13 与 controlHeight 32）', () => {
    expect(DENSITY.default.token?.controlHeight).toBe(32);
    expect(DENSITY.default.token?.controlHeightSM).toBe(28);
    expect(DENSITY.default.token?.fontSize).toBe(14);
    expect(DENSITY.default.components?.Table).toMatchObject({
      cellPaddingBlock: 8,
      cellPaddingInline: 12,
      cellFontSize: 13,
    });
    expect(DENSITY.default.components?.Menu?.itemHeight).toBe(32);
  });

  it('compact 密度档与 §4.10.2 的 compact 列一致', () => {
    expect(DENSITY.compact.token?.controlHeight).toBe(28);
    expect(DENSITY.compact.token?.controlHeightSM).toBe(24);
    expect(DENSITY.compact.token?.fontSize).toBe(13);
    expect(DENSITY.compact.token?.paddingContentHorizontalLG).toBe(16);
    expect(DENSITY.compact.components?.Table).toMatchObject({
      cellPaddingBlock: 4,
      cellPaddingInline: 8,
      cellFontSize: 12,
    });
    expect(DENSITY.compact.components?.Menu?.itemHeight).toBe(30);
  });
});

describe('DensityScope', () => {
  it('默认档把 Table 单元格 token 注册成 8px/12px/13px', () => {
    render(
      withAppTheme(
        <DensityScope>
          <Table rowKey="id" dataSource={[]} columns={[{ title: 'x', dataIndex: 'x' }]} />
        </DensityScope>,
      ),
    );
    const vars = injectedVars();
    expect(vars).toContain('--es-table-cell-padding-block:8px');
    expect(vars).toContain('--es-table-cell-padding-inline:12px');
    expect(vars).toContain('--es-table-cell-font-size:13px');
  });

  it('compact 档把同一批 token 重新注册成 4px/8px/12px', () => {
    render(
      withAppTheme(
        <DensityScope compact>
          <Table rowKey="id" dataSource={[]} columns={[{ title: 'x', dataIndex: 'x' }]} />
        </DensityScope>,
      ),
    );
    const vars = injectedVars();
    expect(vars).toContain('--es-table-cell-padding-block:4px');
    expect(vars).toContain('--es-table-cell-padding-inline:8px');
    expect(vars).toContain('--es-table-cell-font-size:12px');
  });

  it('compact 档同时把控件高降到 28px、正文字号降到 13px', () => {
    render(
      withAppTheme(
        <DensityScope compact>
          <button type="button">ok</button>
        </DensityScope>,
      ),
    );
    const vars = injectedVars();
    expect(vars).toContain('--es-control-height:28px');
    expect(vars).toContain('--es-control-height-sm:24px');
    expect(vars).toContain('--es-font-size:13px');
  });

  it('children 原样渲染，compact 不吞内容', () => {
    render(
      withAppTheme(
        <DensityScope compact>
          <span>紧凑区</span>
        </DensityScope>,
      ),
    );
    expect(screen.getByText('紧凑区')).toBeTruthy();
  });
});
