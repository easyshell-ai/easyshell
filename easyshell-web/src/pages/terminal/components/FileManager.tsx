import React, { useEffect, useEffectEvent, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Button, Input, Tooltip, Typography, Upload, Modal, theme, Progress, message } from 'antd';
import {
  ArrowUpOutlined,
  RightOutlined,
  CloseOutlined,
  FolderAddOutlined,
  FolderOpenOutlined,
  ReloadOutlined,
  UploadOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useFileManager, type FileInfo } from '../hooks/useFileManager';
import type { FileSelectionItem, FileTransferSelection } from '../types';
import { FileTree } from './FileTree';
import FileSelectionBar, { type BatchDownloadState } from './FileSelectionBar';

const { Text } = Typography;

interface FileManagerProps {
  agentId: string;
  visible: boolean;
  onClose?: () => void;
  /** The in-terminal panel keeps its compact width; the standalone page fills the content area. */
  variant?: 'panel' | 'page' | 'card';
  /** Hostname/IP shown above the file browser, when available. */
  hostLabel?: string;
  /** Batch selection is hidden in the narrow terminal side panel. */
  selectable?: boolean;
  canTransfer?: boolean;
  onTransferRequest?: (selection: FileTransferSelection) => void;
  onPathChange?: (agentId: string, path: string) => void;
  refreshToken?: number;
}

const FileManager: React.FC<FileManagerProps> = props => (
  props.visible && props.agentId
    ? <HostFiles key={JSON.stringify([props.agentId, props.variant ?? 'panel'])} {...props} />
    : null
);

const HostFiles = (props: FileManagerProps) => {
  const { agentId, onPathChange, refreshToken } = props;
  const manager = useFileManager(agentId);
  const { currentPath } = manager;
  const lastRefreshToken = useRef(refreshToken);
  const openRoot = useEffectEvent(() => { void manager.navigate('/'); });
  const refresh = useEffectEvent(() => { void manager.refresh(); });

  useEffect(() => { openRoot(); }, []);

  useEffect(() => {
    onPathChange?.(agentId, currentPath);
  }, [agentId, currentPath, onPathChange]);

  useEffect(() => {
    const previous = lastRefreshToken.current;
    lastRefreshToken.current = refreshToken;
    if (previous != null && refreshToken != null && previous !== refreshToken) refresh();
  }, [refreshToken]);

  return <Directory key={currentPath} {...props} manager={manager} />;
};

const Directory = ({
  agentId,
  onClose,
  variant = 'panel',
  hostLabel,
  selectable,
  canTransfer = false,
  onTransferRequest,
  manager,
}: FileManagerProps & { manager: ReturnType<typeof useFileManager> }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [pathInput, setPathInput] = useState(manager.currentPath);
  const [newFolderVisible, setNewFolderVisible] = useState(false);
  const [newFolderName, setNewFolderName] = useState('');
  const [selectedNames, setSelectedNames] = useState<Set<string>>(() => new Set());
  const [batchDownload, setBatchDownload] = useState<BatchDownloadState | null>(null);
  const stopDownloadRef = useRef(false);
  const disposed = useRef(false);

  useLayoutEffect(() => {
    disposed.current = false;
    return () => { disposed.current = true; };
  }, []);

  const {
    files,
    currentPath,
    loading,
    uploadProgress,
    uploadPhase,
    downloadProgress,
    navigate,
    upload,
    download,
    mkdir,
    remove,
    rename,
    refresh,
    goUp,
  } = manager;

  const selectedFiles = useMemo<FileSelectionItem[]>(() => {
    const byName = new Map<string, FileInfo>(files.filter(file => !file.isDir).map(file => [file.name, file]));
    return [...selectedNames]
      .map(name => byName.get(name))
      .filter((file): file is FileInfo => Boolean(file))
      .map(file => ({
        name: file.name,
        size: file.size,
        path: currentPath.endsWith('/') ? `${currentPath}${file.name}` : `${currentPath}/${file.name}`,
      }));
  }, [currentPath, files, selectedNames]);

  // A removed file must not become selected again if its name is reused.
  if (selectedFiles.length !== selectedNames.size) {
    setSelectedNames(new Set(selectedFiles.map(file => file.name)));
  }

  const selectedBytes = useMemo(
    () => selectedFiles.reduce((total, file) => total + file.size, 0),
    [selectedFiles],
  );

  const crumbs = useMemo(() => {
    const segments = currentPath.split('/').filter(Boolean);
    return segments.map((segment, index) => ({
      label: segment,
      path: `/${segments.slice(0, index + 1).join('/')}`,
    }));
  }, [currentPath]);

  const handlePathSubmit = () => {
    if (pathInput && pathInput !== currentPath) {
      void navigate(pathInput);
    }
  };

  const handleNewFolder = () => {
    if (newFolderName.trim()) {
      void mkdir(newFolderName.trim());
      setNewFolderVisible(false);
      setNewFolderName('');
    }
  };

  const handleToggleSelection = (name: string) => {
    setSelectedNames(previous => {
      const next = new Set(previous);
      if (next.has(name)) next.delete(name);
      else next.add(name);
      return next;
    });
  };

  const selectableFiles = files.filter(file => !file.isDir);
  const allSelected = selectableFiles.length > 0 && selectedNames.size === selectableFiles.length;
  const indeterminate = selectedNames.size > 0 && !allSelected;

  const handleToggleAll = () => {
    setSelectedNames(allSelected ? new Set() : new Set(selectableFiles.map(file => file.name)));
  };

  const handleDownloadSelected = async () => {
    if (batchDownload || selectedFiles.length === 0) return;
    if (selectedFiles.length > 200) {
      void message.warning(t('terminal.files.downloadTooMany'));
      return;
    }
    stopDownloadRef.current = false;
    if (selectedFiles.length > 1) {
      void message.info(t('terminal.files.downloadMultipleHint'));
    }
    const total = selectedFiles.length;
    let done = 0;
    let failed = 0;
    setBatchDownload({ done, total, current: selectedFiles[0]?.name ?? null });
    for (const file of selectedFiles) {
      if (stopDownloadRef.current) break;
      setBatchDownload({ done, total, current: file.name });
      const success = await download(file.path, file.name, { silent: true });
      if (disposed.current) return;
      if (!success) failed += 1;
      done += 1;
      setBatchDownload({ done, total, current: null });
    }
    setBatchDownload(null);
    if (!stopDownloadRef.current) {
      if (failed === 0) {
        void message.success(t('terminal.files.downloadBatchDone', { count: done }));
      } else {
        void message.warning(t('terminal.files.downloadPartial', { failed }));
      }
    }
  };

  const handleTransferSelected = () => {
    if (!onTransferRequest || selectedFiles.length === 0) return;
    onTransferRequest({
      sourceAgentId: agentId,
      sourceHostLabel: hostLabel,
      files: selectedFiles,
    });
  };

  const page = variant === 'page';
  const card = variant === 'card';
  return (
    <div
      className={`terminal-file-manager${page ? ' is-page' : ''}${card ? ' is-card' : ''}`}
      data-variant={variant}
      style={page ? {
        background: token.colorBgContainer,
        display: 'flex',
        flexDirection: 'column',
        overflow: 'hidden',
      } : card ? {
        background: token.colorBgContainer,
        display: 'flex',
        flexDirection: 'column',
        height: '100%',
        minHeight: 0,
        overflow: 'hidden',
      } : {
        width: 360,
        background: token.colorBgContainer,
        display: 'flex',
        flexDirection: 'column',
        height: '100%',
        overflow: 'hidden',
      }}
    >
      {!page && !card && (
        <div className="terminal-file-header">
          <div className="terminal-file-header-copy">
            <span className="terminal-file-header-icon"><FolderOpenOutlined /></span>
            <div>
              <strong>{t('terminal.files.title')}</strong>
              {hostLabel && <span>{hostLabel}</span>}
            </div>
          </div>
          <Tooltip title={t('common.close')}>
            <Button type="text" size="small" icon={<CloseOutlined />} onClick={onClose} aria-label={t('common.close')} />
          </Tooltip>
        </div>
      )}

      <div className="terminal-file-toolbar">
        <div className="terminal-file-breadcrumb" aria-label={currentPath}>
          <button type="button" className="terminal-file-crumb" onClick={() => void navigate('/')}>
            <FolderOpenOutlined />
            <span>/</span>
          </button>
          {crumbs.map((crumb, index) => (
            <React.Fragment key={crumb.path}>
              {index > 0 && <RightOutlined className="terminal-file-crumb-separator" />}
              <button
                type="button"
                className="terminal-file-crumb"
                onClick={() => void navigate(crumb.path)}
                title={crumb.path}
              >
                {crumb.label}
              </button>
            </React.Fragment>
          ))}
        </div>
        <div className="terminal-file-toolbar-actions">
          <Tooltip title={t('terminal.files.goUp')}>
            <Button size="small" icon={<ArrowUpOutlined />} onClick={() => void goUp()} disabled={currentPath === '/'} />
          </Tooltip>
          <Tooltip title={t('terminal.files.refresh')}>
            <Button size="small" icon={<ReloadOutlined />} onClick={() => void refresh()} loading={loading} />
          </Tooltip>
          <Tooltip title={t('terminal.files.newFolder')}>
            <Button size="small" icon={<FolderAddOutlined />} onClick={() => setNewFolderVisible(true)} />
          </Tooltip>
          <Upload customRequest={({ file }) => { void upload(file as File); }} showUploadList={false}>
            <Tooltip title={t('terminal.files.upload')}>
              <Button size="small" type="primary" ghost icon={<UploadOutlined />} />
            </Tooltip>
          </Upload>
        </div>
      </div>

      <div className="terminal-file-path-row">
        <Input
          size="small"
          value={pathInput}
          onChange={event => setPathInput(event.target.value)}
          onPressEnter={handlePathSubmit}
          prefix={<FolderOpenOutlined />}
          placeholder={t('terminal.files.pathPlaceholder')}
          aria-label={t('terminal.files.pathPlaceholder')}
        />
        <Button size="small" onClick={handlePathSubmit} disabled={!pathInput.trim() || pathInput === currentPath}>
          {t('terminal.files.go')}
        </Button>
      </div>

      <div className="terminal-file-summary">
        <Text type="secondary">{t('terminal.files.itemCount', { count: files.length })}</Text>
        <Text type="secondary" ellipsis={{ tooltip: currentPath }}>{currentPath}</Text>
      </div>

      {(selectable ?? variant !== 'panel') && selectableFiles.length > 0 && (
        <FileSelectionBar
          totalFiles={selectableFiles.length}
          selectedCount={selectedFiles.length}
          selectedBytes={selectedBytes}
          allSelected={allSelected}
          indeterminate={indeterminate}
          onToggleAll={handleToggleAll}
          onDownload={() => void handleDownloadSelected()}
          onStopDownload={() => { stopDownloadRef.current = true; }}
          onTransfer={onTransferRequest ? handleTransferSelected : undefined}
          transferDisabled={!canTransfer}
          onClear={() => setSelectedNames(new Set())}
          downloadState={batchDownload}
        />
      )}

      {uploadProgress !== null && (
        <div className="terminal-file-progress">
          <Progress
            percent={uploadProgress}
            size="small"
            status="active"
            strokeColor={uploadPhase === 'transferring' ? token.colorWarning : undefined}
            format={percent => uploadPhase === 'transferring'
              ? t('terminal.files.transferring')
              : `${t('terminal.files.upload')} ${percent}%`}
          />
        </div>
      )}

      {downloadProgress !== null && (
        <div className="terminal-file-progress">
          <Progress
            percent={downloadProgress}
            size="small"
            status="active"
            strokeColor={token.colorSuccess}
            format={percent => `${t('terminal.files.download')} ${percent}%`}
          />
        </div>
      )}

      <FileTree
        files={files}
        loading={loading}
        currentPath={currentPath}
        onNavigate={path => void navigate(path)}
        onDownload={download}
        onDelete={remove}
        onRename={rename}
        selectable={selectable ?? variant !== 'panel'}
        selected={selectedNames}
        onToggleSelection={handleToggleSelection}
      />

      <Modal
        title={t('terminal.files.newFolder')}
        open={newFolderVisible}
        onOk={handleNewFolder}
        onCancel={() => {
          setNewFolderVisible(false);
          setNewFolderName('');
        }}
        width={300}
        okText={t('common.confirm')}
        cancelText={t('common.cancel')}
      >
        <Input
          autoFocus
          value={newFolderName}
          onChange={event => setNewFolderName(event.target.value)}
          onPressEnter={handleNewFolder}
          placeholder={t('terminal.files.newFolderName')}
        />
      </Modal>
    </div>
  );
};

export default FileManager;
