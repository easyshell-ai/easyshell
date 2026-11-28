import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import FileManager from './FileManager';

const { downloadMock, navigateMock } = vi.hoisted(() => ({
  downloadMock: vi.fn(),
  navigateMock: vi.fn(),
}));

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock('../hooks/useFileManager', () => ({
  useFileManager: () => ({
    files: [
      { name: 'a.log', isDir: false, size: 10, mode: '-rw-r--r--', modTime: 1 },
      { name: 'b.log', isDir: false, size: 20, mode: '-rw-r--r--', modTime: 1 },
      { name: 'folder', isDir: true, size: 0, mode: 'drwxr-xr-x', modTime: 1 },
    ],
    currentPath: '/tmp',
    loading: false,
    error: null,
    uploadProgress: null,
    uploadPhase: null,
    downloadProgress: null,
    navigate: navigateMock,
    upload: vi.fn(),
    download: downloadMock,
    mkdir: vi.fn(),
    remove: vi.fn(),
    rename: vi.fn(),
    refresh: vi.fn(),
    goUp: vi.fn(),
  }),
}));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({
      matches: false,
      addListener() {},
      removeListener() {},
      addEventListener() {},
      removeEventListener() {},
    }),
  });
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  };
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe('file manager batch selection', () => {
  it('downloads selected files one by one and keeps folders out of the selection', async () => {
    downloadMock.mockResolvedValue(true);
    render(<FileManager agentId="host-a" visible variant="card" selectable canTransfer={false} />);

    const checkboxes = screen.getAllByRole('checkbox');
    expect(checkboxes).toHaveLength(4);
    expect(checkboxes[1].hasAttribute('disabled')).toBe(true);

    fireEvent.click(checkboxes[2]);
    fireEvent.click(checkboxes[3]);
    fireEvent.click(await screen.findByText('terminal.files.download'));

    await waitFor(() => expect(downloadMock).toHaveBeenCalledTimes(2));
    expect(downloadMock).toHaveBeenNthCalledWith(1, '/tmp/a.log', 'a.log', { silent: true });
    expect(downloadMock).toHaveBeenNthCalledWith(2, '/tmp/b.log', 'b.log', { silent: true });
  });
});
