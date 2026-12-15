import type { ReactNode } from 'react';
import { Card, Skeleton } from 'antd';
import { DensityScope } from './density';
import './PageShell.css';

export interface PageShellProps {
  /** The page heading, also used for assistive navigation. */
  title: ReactNode;
  /** Leading icon or labelled navigation control. */
  icon?: ReactNode;
  /** Supporting text below the title. */
  description?: ReactNode;
  /** Header actions: at most one primary and three secondary actions (§4.3). */
  extra?: ReactNode;
  /** Filter region uses compact density and Card bodyPaddingSM (§4.10.3). */
  filter?: ReactNode;
  /** Replace the body with a loading skeleton. */
  loading?: boolean;
  children?: ReactNode;
}

/**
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
        <h1 className="es-page-title-text">{title}</h1>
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
