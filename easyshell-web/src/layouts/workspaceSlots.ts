import { createContext } from 'react';

export interface ChatResume {
  path: string;
  title: string;
}

/** The chat route owns its controls and data even when rendered in the shared frame. */
export const WorkspaceSlots = createContext<{
  contentWidth: number;
  sidebar: HTMLDivElement | null;
  header: HTMLDivElement | null;
  closeDrawer: () => void;
  remember: (session: ChatResume | null) => void;
} | null>(null);
