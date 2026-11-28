import type { ComponentProps } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import FileSelectionBar from './FileSelectionBar';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));

function renderBar(overrides: Partial<ComponentProps<typeof FileSelectionBar>> = {}) {
  const props: ComponentProps<typeof FileSelectionBar> = {
    totalFiles: 3,
    selectedCount: 2,
    selectedBytes: 2048,
    allSelected: false,
    indeterminate: true,
    onToggleAll: vi.fn(),
    onDownload: vi.fn(),
    onStopDownload: vi.fn(),
    onTransfer: vi.fn(),
    onClear: vi.fn(),
    downloadState: null,
    ...overrides,
  };
  return { ...render(<FileSelectionBar {...props} />), props };
}

afterEach(cleanup);

describe('file selection bar', () => {
  it('runs download, transfer and clear actions for the current selection', () => {
    const { props } = renderBar();
    fireEvent.click(screen.getByText('terminal.files.download'));
    fireEvent.click(screen.getByText('terminal.files.transfer'));
    fireEvent.click(screen.getByText('terminal.files.clearSelection'));
    expect(props.onDownload).toHaveBeenCalledOnce();
    expect(props.onTransfer).toHaveBeenCalledOnce();
    expect(props.onClear).toHaveBeenCalledOnce();
  });

  it('disables actions without a selection', () => {
    renderBar({ selectedCount: 0, indeterminate: false });
    expect(screen.getByText('terminal.files.download').closest('button')?.hasAttribute('disabled')).toBe(true);
    expect(screen.getByText('terminal.files.transfer').closest('button')?.hasAttribute('disabled')).toBe(true);
    expect(screen.getByText('terminal.files.clearSelection').closest('button')?.hasAttribute('disabled')).toBe(true);
  });

  it('shows progress and stop while a batch download is running', () => {
    const { props } = renderBar({
      downloadState: { done: 1, total: 3, current: 'b.log' },
    });
    expect(screen.getByText('terminal.files.downloadingCount')).toBeTruthy();
    expect(screen.getByText('b.log')).toBeTruthy();
    fireEvent.click(screen.getByText('terminal.files.stop'));
    expect(props.onStopDownload).toHaveBeenCalledOnce();
  });
});
