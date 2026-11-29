import React, { useState } from 'react';
import { Button, Checkbox, Empty, Input, Modal, Spin, Tooltip, theme } from 'antd';
import {
  CheckOutlined,
  CloseOutlined,
  CodeOutlined,
  DeleteOutlined,
  DownloadOutlined,
  EditOutlined,
  FileImageOutlined,
  FileOutlined,
  FileTextOutlined,
  FileZipOutlined,
  FolderOpenOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type { FileInfo } from '../hooks/useFileManager';

interface FileTreeProps {
  files: FileInfo[];
  loading: boolean;
  currentPath: string;
  onNavigate: (path: string) => void;
  onDownload: (path: string, fileName: string) => void;
  onDelete: (path: string) => void;
  onRename: (oldPath: string, newPath: string) => void;
  selectable?: boolean;
  selected?: Set<string>;
  onToggleSelection?: (name: string) => void;
}

function modTimeMillis(value: number): number {
  // Agents report milliseconds; older agents may report seconds.
  return value > 100_000_000_000 ? value : value * 1000;
}

function fileMoment(item: FileInfo): dayjs.Dayjs | null {
  const raw = (item.modTime ?? (item as FileInfo & { modifiedAt?: number | string }).modifiedAt) as number | string | undefined;
  if (raw == null || raw === '') return null;
  const numeric = typeof raw === 'string' ? Number(raw) : raw;
  const parsed = Number.isFinite(numeric) ? dayjs(modTimeMillis(numeric)) : dayjs(raw);
  return parsed.isValid() ? parsed : null;
}

function fileKind(item: FileInfo): 'folder' | 'image' | 'archive' | 'code' | 'text' | 'file' {
  if (item.isDir) return 'folder';
  const ext = item.name.includes('.') ? item.name.split('.').pop()?.toLowerCase() ?? '' : '';
  if (['png', 'jpg', 'jpeg', 'gif', 'webp', 'svg', 'ico'].includes(ext)) return 'image';
  if (['zip', 'gz', 'tgz', 'tar', 'bz2', 'xz', '7z', 'rar'].includes(ext)) return 'archive';
  if (['js', 'jsx', 'ts', 'tsx', 'py', 'go', 'sh', 'bash', 'java', 'css', 'html', 'json', 'yml', 'yaml', 'conf', 'ini', 'xml', 'sql'].includes(ext)) return 'code';
  if (['log', 'txt', 'md', 'csv'].includes(ext)) return 'text';
  return 'file';
}

function fileIcon(kind: ReturnType<typeof fileKind>): React.ReactNode {
  if (kind === 'folder') return <FolderOpenOutlined />;
  if (kind === 'image') return <FileImageOutlined />;
  if (kind === 'archive') return <FileZipOutlined />;
  if (kind === 'code') return <CodeOutlined />;
  if (kind === 'text') return <FileTextOutlined />;
  return <FileOutlined />;
}

export const FileTree: React.FC<FileTreeProps> = ({
  files,
  loading,
  currentPath,
  onNavigate,
  onDownload,
  onDelete,
  onRename,
  selectable = false,
  selected = new Set<string>(),
  onToggleSelection,
}) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [editingFile, setEditingFile] = useState<string | null>(null);
  const [editName, setEditName] = useState('');

  const formatSize = (bytes: number) => {
    if (bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB', 'TB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return `${parseFloat((bytes / Math.pow(k, i)).toFixed(2))} ${sizes[i]}`;
  };

  const getFullPath = (fileName: string) => currentPath.endsWith('/')
    ? `${currentPath}${fileName}`
    : `${currentPath}/${fileName}`;

  const sortedFiles = [...files].sort((a, b) => {
    if (a.isDir && !b.isDir) return -1;
    if (!a.isDir && b.isDir) return 1;
    return a.name.localeCompare(b.name);
  });

  const handleDelete = (file: FileInfo) => {
    Modal.confirm({
      title: t('terminal.files.delete'),
      content: t('terminal.files.deleteConfirm', { name: file.name }),
      okText: t('common.confirm'),
      cancelText: t('common.cancel'),
      okButtonProps: { danger: true },
      onOk: () => onDelete(getFullPath(file.name)),
    });
  };

  const startEdit = (file: FileInfo) => {
    setEditingFile(file.name);
    setEditName(file.name);
  };

  const submitEdit = (oldName: string) => {
    if (editName && editName !== oldName) {
      onRename(getFullPath(oldName), getFullPath(editName));
    }
    setEditingFile(null);
  };

  const cancelEdit = () => {
    setEditingFile(null);
    setEditName('');
  };

  if (loading && files.length === 0) {
    return <div className="terminal-file-loading"><Spin size="small" /></div>;
  }

  if (sortedFiles.length === 0) {
    return <div className="terminal-file-empty">
      <Empty
        image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={<span className="terminal-file-empty-copy">
          <strong>{t('terminal.files.emptyDirectory')}</strong>
          <small>{t('terminal.files.emptyHint')}</small>
        </span>}
      />
    </div>;
  }

  return (
    <div className="terminal-file-list" role="list">
      {sortedFiles.map(item => {
        const isEditing = editingFile === item.name;
        const time = fileMoment(item);
        const timeText = time ? time.format('MM-DD HH:mm') : '—';
        const timeTitle = time ? time.format('YYYY-MM-DD HH:mm') : '—';
        const kind = fileKind(item);
        return (
          <div
            className={`terminal-file-row is-${kind}${selected.has(item.name) ? ' is-selected' : ''}`}
            key={item.name}
            role="listitem"
          >
            {selectable && (
              <span className="terminal-file-check">
                <Checkbox
                  checked={selected.has(item.name)}
                  disabled={item.isDir}
                  onChange={() => onToggleSelection?.(item.name)}
                  aria-label={t('terminal.files.selectFile', { name: item.name })}
                />
              </span>
            )}
            <span className="terminal-file-icon-tile">{fileIcon(kind)}</span>
            <div className="terminal-file-text">
              {isEditing ? (
                <Input
                  size="small"
                  value={editName}
                  onChange={event => setEditName(event.target.value)}
                  onPressEnter={() => submitEdit(item.name)}
                  onBlur={() => cancelEdit()}
                  autoFocus
                />
              ) : (
                <Tooltip title={item.name} mouseEnterDelay={0.45}>
                  <button
                    type="button"
                    className="terminal-file-name"
                    data-dir={item.isDir ? 'true' : 'false'}
                    onClick={() => { if (item.isDir) onNavigate(getFullPath(item.name)); }}
                  >
                    {item.name}
                  </button>
                </Tooltip>
              )}
              <Tooltip title={`${item.mode || ''} · ${timeTitle}`}>
                <span className="terminal-file-meta">
                  {!item.isDir && <span className="terminal-file-size">{formatSize(item.size)}</span>}
                  {!item.isDir && <span aria-hidden="true">·</span>}
                  <span>{timeText}</span>
                </span>
              </Tooltip>
            </div>
            <div className="terminal-file-actions">
              {isEditing ? (
                <>
                  <Button
                    type="text"
                    size="small"
                    icon={<CheckOutlined />}
                    onMouseDown={event => event.preventDefault()}
                    onClick={() => submitEdit(item.name)}
                    style={{ color: token.colorSuccess }}
                  />
                  <Button
                    type="text"
                    size="small"
                    icon={<CloseOutlined />}
                    onMouseDown={event => event.preventDefault()}
                    onClick={cancelEdit}
                  />
                </>
              ) : (
                <>
                  {!item.isDir && (
                    <Tooltip title={t('terminal.files.download')}>
                      <Button type="text" size="small" icon={<DownloadOutlined />} onClick={() => onDownload(getFullPath(item.name), item.name)} />
                    </Tooltip>
                  )}
                  <Tooltip title={t('terminal.files.rename')}>
                    <Button type="text" size="small" icon={<EditOutlined />} onClick={() => startEdit(item)} />
                  </Tooltip>
                  <Tooltip title={t('terminal.files.delete')}>
                    <Button type="text" danger size="small" icon={<DeleteOutlined />} onClick={() => handleDelete(item)} />
                  </Tooltip>
                </>
              )}
            </div>
          </div>
        );
      })}
    </div>
  );
};
