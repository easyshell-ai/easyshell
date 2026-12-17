import type { ReactNode } from 'react';
import type { Workspace } from './navigation';

type IconName = Workspace['key'] | 'search' | 'update';

const glyphs: Record<IconName, ReactNode> = {
  chat: <>
    <path className="es-icon-surface" d="M21 11.5c0 4.85-4.03 8.5-9 8.5a9.6 9.6 0 0 1-3.86-.8l-4.02 1.38a.57.57 0 0 1-.72-.73l1.25-3.92A8.08 8.08 0 0 1 3 11.5C3 6.7 7.03 3 12 3s9 3.7 9 8.5Z" />
    <path d="M8.25 10h7.5M8.25 13.5h4.5" />
  </>,
  ops: <>
    <path className="es-icon-surface" d="M11.5 6.25H9a6 6 0 0 0-6 6v2.5a6 6 0 0 0 6 6h6a6 6 0 0 0 6-6v-2.5" />
    <path d="M8.5 12.5v2.25m7-2.25v2.25" strokeWidth="2.25" />
    <path className="es-icon-surface" d="M18 2c.53 2.87 1.38 3.72 4.25 4.25C19.38 6.78 18.53 7.63 18 10.5c-.53-2.87-1.38-3.72-4.25-4.25C16.62 5.72 17.47 4.87 18 2Z" />
  </>,
  resources: <>
    <rect className="es-icon-surface" x="3" y="3.5" width="18" height="7" rx="2.5" />
    <rect className="es-icon-surface" x="3" y="13.5" width="18" height="7" rx="2.5" />
    <path d="M7 7h.5M7 17h.5" strokeWidth="2.2" />
  </>,
  knowledge: <>
    <path className="es-icon-surface" d="M12 6.15c-2.23-1.7-5.16-2.34-8.34-1.8a1.37 1.37 0 0 0-1.16 1.38v11.59c0 .78.68 1.39 1.46 1.27 3.13-.5 5.98.08 8.04 1.61 2.06-1.53 4.91-2.11 8.04-1.61.78.12 1.46-.49 1.46-1.27V5.73c0-.69-.5-1.27-1.16-1.38-3.18-.54-6.11.1-8.34 1.8Z" />
    <path d="M12 6.15V20" />
  </>,
  review: <>
    <path className="es-icon-surface" d="M4 6.8c0-.9.57-1.55 1.48-1.74 2.08-.43 3.94-1.24 5.54-2.18a1.94 1.94 0 0 1 1.96 0c1.6.94 3.46 1.75 5.54 2.18C19.43 5.25 20 5.9 20 6.8v4.05c0 4.65-2.69 8.24-7.24 10.41a1.78 1.78 0 0 1-1.52 0C6.69 19.09 4 15.5 4 10.85Z" />
    <path d="m8.6 11.8 2.3 2.3 4.6-4.65" />
  </>,
  settings: <>
    <path className="es-icon-surface" d="M10.8 2.5h2.4a1.35 1.35 0 0 1 1.32 1.06l.2.88a2.15 2.15 0 0 0 2.6 1.5l.86-.25a1.35 1.35 0 0 1 1.54.63l1.2 2.08a1.35 1.35 0 0 1-.23 1.65l-.66.61a2.15 2.15 0 0 0 0 2.68l.66.61c.45.43.55 1.12.23 1.65l-1.2 2.08a1.35 1.35 0 0 1-1.54.63l-.86-.25a2.15 2.15 0 0 0-2.6 1.5l-.2.88a1.35 1.35 0 0 1-1.32 1.06h-2.4a1.35 1.35 0 0 1-1.32-1.06l-.2-.88a2.15 2.15 0 0 0-2.6-1.5l-.86.25a1.35 1.35 0 0 1-1.54-.63l-1.2-2.08a1.35 1.35 0 0 1 .23-1.65l.66-.61a2.15 2.15 0 0 0 0-2.68l-.66-.61a1.35 1.35 0 0 1-.23-1.65l1.2-2.08a1.35 1.35 0 0 1 1.54-.63l.86.25a2.15 2.15 0 0 0 2.6-1.5l.2-.88A1.35 1.35 0 0 1 10.8 2.5Z" />
    <circle cx="12" cy="12" r="3.3" />
  </>,
  search: <><circle cx="10.5" cy="10.5" r="7.25" /><path d="m16 16 5 5" /></>,
  update: <path d="M12 20V4m-7 7 7-7 7 7" />,
};

export default function WorkspaceIcon({ name }: { name: IconName }) {
  return <svg className="es-workspace-icon" width="1em" height="1em" viewBox="0 0 24 24"
    aria-hidden="true" focusable="false" stroke="currentColor" strokeWidth="1.75"
    strokeLinecap="round" strokeLinejoin="round" fill="none">
    {glyphs[name]}
  </svg>;
}
