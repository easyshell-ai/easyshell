import type { ReactNode } from 'react';
import { Card, Skeleton } from 'antd';
import { DensityScope } from './density';
import './PageShell.css';

export interface PageShellProps {
  /** Page title: H3, 20 px, weight 600. */
  title: ReactNode;
  /** Optional 16 px colorPrimary icon before the title. */
  icon?: ReactNode;
  /** Optional 12 px colorTextTertiary description below the title. */
  description?: ReactNode;
  /** Header actions: at most one primary and three secondary actions (§4.3). */
  extra?: ReactNode;
  /** Filter region uses compact density and Card bodyPaddingSM (§4.10.3). */
  filter?: ReactNode;
  /** When true, replace content with a loading skeleton. The four complete PageSkeleton variants are planned for W3 (§4.10.3). */
  loading?: boolean;
  children?: ReactNode;
}

/**
 * Shared page layout (frontend-redesign-design-v3.md §4.10.3).
 *
 * The header pairs a title (20 px, weight 600) and icon with the page actions.
 * An optional description uses 12 px tertiary text. The optional filters use a compact
 * Card. Content follows below with 16 px spacing between sections.
 *
 * List, workspace, and detail pages supply their own filters and content.
 * PageShell holds no business state and does not fetch data.
 */
const PageShell: React.FC<PageShellProps> = ({
  title,
  icon,
  description,
  extra,
  filter,
  loading = false,
  children,
}) => (
  <div className="es-page">
    <div className="es-page-header">
      <div className="es-page-title">
        {icon && <span className="es-page-title-icon">{icon}</span>}
        <h3 className="es-page-title-text">{title}</h3>
      </div>
      {extra && <div className="es-page-extra">{extra}</div>}
    </div>

    {description && <p className="es-page-description">{description}</p>}

    {filter && (
      <DensityScope compact>
        <Card size="small" className="es-page-filter" styles={{ body: { padding: 12 } }}>
          {filter}
        </Card>
      </DensityScope>
    )}

    <div className="es-page-body">
      {loading ? (
        <Card className="es-page-skeleton">
          <Skeleton active title={{ width: 240 }} paragraph={{ rows: 4 }} />
        </Card>
      ) : (
        children
      )}
    </div>
  </div>
);

export default PageShell;
