import { Button, Checkbox, Tooltip, Typography } from 'antd';
import { DownloadOutlined, SendOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';

export interface BatchDownloadState {
  done: number;
  total: number;
  current: string | null;
}

interface FileSelectionBarProps {
  totalFiles: number;
  selectedCount: number;
  selectedBytes: number;
  allSelected: boolean;
  indeterminate: boolean;
  onToggleAll: () => void;
  onDownload: () => void;
  onStopDownload: () => void;
  onTransfer?: () => void;
  onClear: () => void;
  downloadState: BatchDownloadState | null;
  transferDisabled?: boolean;
}

function formatSize(bytes: number): string {
  if (!bytes) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const index = Math.min(units.length - 1, Math.floor(Math.log(bytes) / Math.log(1024)));
  return `${parseFloat((bytes / 1024 ** index).toFixed(2))} ${units[index]}`;
}

export default function FileSelectionBar({
  totalFiles,
  selectedCount,
  selectedBytes,
  allSelected,
  indeterminate,
  onToggleAll,
  onDownload,
  onStopDownload,
  onTransfer,
  onClear,
  downloadState,
  transferDisabled = false,
}: FileSelectionBarProps) {
  const { t } = useTranslation();

  return (
    <div className="terminal-file-selection-bar">
      <div className="terminal-file-selection-main">
        <Checkbox
          checked={allSelected}
          indeterminate={indeterminate}
          disabled={totalFiles === 0}
          onChange={onToggleAll}
        >
          <span className="terminal-file-selection-label">{t('terminal.files.selectAll')}</span>
        </Checkbox>
        {selectedCount > 0 && (
          <Typography.Text type="secondary" className="terminal-file-selection-count">
            {t('terminal.files.selectedSummary', {
              count: selectedCount,
              size: formatSize(selectedBytes),
            })}
          </Typography.Text>
        )}
      </div>

      {downloadState ? (
        <div className="terminal-file-selection-progress" role="status">
          <span className="terminal-file-selection-progress-count">
            {t('terminal.files.downloadingCount', {
              done: downloadState.done,
              total: downloadState.total,
            })}
          </span>
          {downloadState.current && (
            <Tooltip title={downloadState.current}>
              <span className="terminal-file-selection-current">{downloadState.current}</span>
            </Tooltip>
          )}
          <Button size="small" onClick={onStopDownload}>
            {t('terminal.files.stop')}
          </Button>
        </div>
      ) : (
        <div className="terminal-file-selection-actions">
          <Tooltip title={t('terminal.files.downloadSelectedHint')}>
            <Button
              size="small"
              icon={<DownloadOutlined />}
              disabled={selectedCount === 0}
              onClick={onDownload}
            >
              {t('terminal.files.download')}
            </Button>
          </Tooltip>
          {onTransfer && (
            <Tooltip
              title={
                transferDisabled
                  ? t('terminal.files.openTargetHostHint')
                  : t('terminal.files.transferHint')
              }
            >
              <Button
                size="small"
                icon={<SendOutlined />}
                disabled={selectedCount === 0 || transferDisabled}
                onClick={onTransfer}
              >
                {t('terminal.files.transfer')}
              </Button>
            </Tooltip>
          )}
          <Button size="small" type="text" disabled={selectedCount === 0} onClick={onClear}>
            {t('terminal.files.clearSelection')}
          </Button>
        </div>
      )}
    </div>
  );
}
