export type ConnectionStatus = 'connecting' | 'connected' | 'disconnected';

export interface TerminalTab {
  id: string;
  label: string;
  agentId: string;
  status: ConnectionStatus;
}

export interface FileSelectionItem {
  path: string;
  name: string;
  size: number;
}

export interface FileTransferSelection {
  sourceAgentId: string;
  sourceHostLabel?: string;
  files: FileSelectionItem[];
}

export interface TerminalSettings {
  fontSize: number;
  fontFamily: string;
  theme: 'dark' | 'dracula' | 'solarized' | 'monokai' | 'light';
  scrollback: number;
}

export const MAX_TABS = 8;

export const statusConfig: Record<ConnectionStatus, { color: string; textKey: string }> = {
  connecting: { color: '#faad14', textKey: 'terminal.connecting' },
  connected: { color: '#52c41a', textKey: 'terminal.connected' },
  disconnected: { color: '#ff4d4f', textKey: 'terminal.disconnected' },
};

/**
 * Warm Carbon terminal palette. It shares the system's terracotta accent and
 * warm neutrals so the terminal no longer reads as a cold blue rectangle.
 */
export const terminalTheme = {
  background: '#141413',
  foreground: '#faf9f5',
  cursor: '#cc785c',
  cursorAccent: '#141413',
  selectionBackground: 'rgba(204, 120, 92, 0.28)',
  selectionForeground: '#ffffff',
  black: '#1f1e1b',
  red: '#e88b84',
  green: '#9ecb9b',
  yellow: '#e8c07d',
  blue: '#8db4d9',
  magenta: '#c9a7d9',
  cyan: '#8fc8c0',
  white: '#e8e4dc',
  brightBlack: '#6c6a64',
  brightRed: '#f2a7a0',
  brightGreen: '#b8deb4',
  brightYellow: '#f0d29a',
  brightBlue: '#a8c9e8',
  brightMagenta: '#ddc0ea',
  brightCyan: '#a9ded6',
  brightWhite: '#ffffff',
};
