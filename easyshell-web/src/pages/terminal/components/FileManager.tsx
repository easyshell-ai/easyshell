import React, { useEffect, useMemo, useState } from 'react';
import { Button, Input, Tooltip, Typography, Upload, Modal, theme, Progress } from 'antd';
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
import { useFileManager } from '../hooks/useFileManager';
import { FileTree } from './FileTree';

const { Text } = Typography;

interface FileManagerProps {
  agentId: string;
  visible: boolean;
  onClose?: () => void;
  /** The in-terminal panel keeps its compact width; the standalone page fills the content area. */
  variant?: 'panel' | 'page' | 'card';
  /** Hostname/IP shown above the file browser, when available. */
  hostLabel?: string;
}

const FileManager: React.FC<FileManagerProps> = ({
  agentId,
  visible,
  onClose,
  variant = 'panel',
  hostLabel,
}) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [pathInput, setPathInput] = useState('/');
  const [newFolderVisible, setNewFolderVisible] = useState(false);
  const [newFolderName, setNewFolderName] = useState('');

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
  } = useFileManager(agentId);

  useEffect(() => {
    if (visible && agentId) {
      void navigate('/');
    }
  }, [visible, agentId, navigate]);

  useEffect(() => {
    setPathInput(currentPath);
  }, [currentPath]);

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

  if (!visible) return null;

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
