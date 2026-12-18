import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import FileManager from './FileManager';

const { downloadMock, navigateMock, listing } = vi.hoisted(() => ({
  downloadMock: vi.fn(),
  navigateMock: vi.fn(),
  listing: { path: '/tmp', includeFirst: true },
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
    ].slice(listing.includeFirst ? 0 : 1),
    currentPath: listing.path,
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
  listing.path = '/tmp';
  listing.includeFirst = true;
  vi.clearAllMocks();
});

describe('file manager batch selection', () => {
  it('prunes removed names on refresh and scopes selections and edits to a directory', () => {
    const manager = () => <FileManager agentId="host-a" visible variant="card" />;
    const view = render(manager());
    const path = () => screen.getByLabelText<HTMLInputElement>('terminal.files.pathPlaceholder');
    const checks = () => screen.getAllByRole<HTMLInputElement>('checkbox');
    fireEvent.click(checks()[0]);
    fireEvent.change(path(), { target: { value: '/edited' } });
    listing.includeFirst = false;
    view.rerender(manager());
    listing.includeFirst = true;
    view.rerender(manager());
    expect(path().value).toBe('/edited');
    expect(checks()[2].checked).toBe(false);
    expect(checks()[3].checked).toBe(true);
    listing.path = '/other';
    view.rerender(manager());
    expect(path().value).toBe('/other');
    expect(checks()[3].checked).toBe(false);
    expect(navigateMock).toHaveBeenCalledTimes(1);
  });

  it('drops pending downloads and selections when replacing a host with a case-distinct ID', async () => {
    let finish!: (ok: boolean) => void;
    downloadMock.mockReturnValueOnce(new Promise<boolean>(resolve => { finish = resolve; }));
    const view = render(<FileManager agentId="host-a" visible variant="card" />);
    fireEvent.click(screen.getAllByRole('checkbox')[0]);
    fireEvent.click(screen.getByText('terminal.files.download'));
    view.rerender(<FileManager agentId="Host-a" visible variant="card" />);
    await act(async () => { finish(true); });
    expect(downloadMock).toHaveBeenCalledTimes(1);
    expect(screen.getAllByRole<HTMLInputElement>('checkbox')[0].checked).toBe(false);
  });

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
