import type { ReactNode } from 'react';
import { ConfigProvider } from 'antd';
import { DENSITY } from './layoutConstants';

/**
 * Compact density scope (§4.10.2).
 *
 * Ant Design 6 declares component tokens on the component's root element, for
 * example :where(.css-hash).es.ant-table. An inherited CSS variable cannot override
 * that declaration. A nested ConfigProvider registers overrides for the subtree.
 *
 * Set only token and components on the nested theme. Inherit algorithm and
 * cssVar from the parent so the subtree uses the same --es-* names and palette.
 */
export const DensityScope: React.FC<{ compact?: boolean; children: ReactNode }> = ({
  compact = false,
  children,
}) => (
  <ConfigProvider theme={compact ? DENSITY.compact : undefined}>{children}</ConfigProvider>
);

export default DensityScope;
