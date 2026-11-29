import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import BatchUploadModal from './BatchUploadModal';
import { createRemoteDirectory, uploadFileToHost } from '../../../api/files';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock('../../../api/files', () => ({
  createRemoteDirectory: vi.fn(),
  listRemoteFiles: vi.fn(),
  uploadFileToHost: vi.fn(),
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

describe('batch upload modal', () => {
  it('creates the target directory and uploads the selected files', async () => {
    vi.mocked(createRemoteDirectory).mockResolvedValue();
    vi.mocked(uploadFileToHost).mockResolvedValue();
    const onCompleted = vi.fn();
    render(
      <BatchUploadModal
        open
        onClose={vi.fn()}
        hosts={[{ id: 'host-a', label: 'prod-web-01', online: true }]}
        defaultDir="/opt/app"
        onCompleted={onCompleted}
      />,
    );

    const input = document.querySelector('input[type="file"]') as HTMLInputElement;
    const file = new File(['hello'], 'a.log', { type: 'text/plain' });
    fireEvent.change(input, { target: { files: [file] } });

    const start = await screen.findByText('terminal.files.start');
    await waitFor(() => expect(start.closest('button')?.hasAttribute('disabled')).toBe(false));
    fireEvent.click(start);

    await waitFor(() => expect(uploadFileToHost).toHaveBeenCalledOnce());
    expect(createRemoteDirectory).toHaveBeenCalledWith('host-a', '/opt/app');
    expect(uploadFileToHost).toHaveBeenCalledWith(
      'host-a',
      '/opt/app',
      file,
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );
    await waitFor(() => expect(onCompleted).toHaveBeenCalledWith(['host-a']));
  });
});
