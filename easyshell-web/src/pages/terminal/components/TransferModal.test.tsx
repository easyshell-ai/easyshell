import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import TransferModal from './TransferModal';
import { transferFile } from '../../../api/files';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock('../../../api/files', () => ({
  transferFile: vi.fn(),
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

describe('transfer modal', () => {
  it('transfers every selected file one by one and reports completion', async () => {
    vi.mocked(transferFile).mockResolvedValue({ targetPath: '/backup/a.log', skipped: false });
    const onCompleted = vi.fn();

    render(
      <TransferModal
        open
        source={{
          sourceAgentId: 'source',
          sourceHostLabel: 'prod-web-01',
          files: [
            { path: '/data/a.log', name: 'a.log', size: 10 },
            { path: '/data/b.log', name: 'b.log', size: 20 },
          ],
        }}
        targets={[{ id: 'target', label: 'prod-db-01', path: '/backup', online: true }]}
        onClose={vi.fn()}
        onCompleted={onCompleted}
      />,
    );

    fireEvent.click(await screen.findByText('terminal.files.start'));

    await waitFor(() => expect(transferFile).toHaveBeenCalledTimes(2));
    expect(transferFile).toHaveBeenNthCalledWith(
      1,
      expect.objectContaining({
        sourceAgentId: 'source',
        targetAgentId: 'target',
        sourcePath: '/data/a.log',
        targetPath: '/backup',
        conflictPolicy: 'rename',
        createTargetDir: true,
      }),
      expect.any(AbortSignal),
    );
    await waitFor(() => expect(onCompleted).toHaveBeenCalledWith('target'));
  });
});
