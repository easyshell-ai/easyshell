import type { ReactNode } from 'react';
import { Link } from 'react-router-dom';
import './detail-drawer.css';

type DetailActionLinkProps = { icon: ReactNode; children: ReactNode } &
  ({ to: string; href?: never } | { href: string; to?: never });

export default function DetailActionLink({ icon, children, to, href }: DetailActionLinkProps) {
  const content = <>
    <span className="es-detail-action-icon" aria-hidden="true">{icon}</span>
    <span>{children}</span>
  </>;
  return to != null
    ? <Link to={to} className="es-detail-action">{content}</Link>
    : <a href={href} className="es-detail-action">{content}</a>;
}
