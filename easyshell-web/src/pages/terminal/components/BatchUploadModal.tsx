import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Checkbox,
  Empty,
  Input,
  Modal,
  Progress,
  Space,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd';
import { UploadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  createRemoteDirectory,
  listRemoteFiles,
  uploadFileToHost,
} from '../../../api/files';

export interface BatchUploadHost {
  id: string;
  label: string;
  online: boolean;
}

type UploadTaskStatus = 'queued' | 'creating-dir' | 'uploading' | 'processing' | 'done' | 'failed' | 'canceled';

interface UploadTask {
  id: string;
  hostId: string;
  hostLabel: string;
  file: File;
  targetDir: string;
  status: UploadTaskStatus;
  progress: number;
  error?: string;
}

interface BatchUploadModalProps {
  open: boolean;
  onClose: () => void;
  hosts: BatchUploadHost[];
  defaultDir: string;
  onCompleted: (hostIds: string[]) => void;
}

const MAX_FILES = 20;
const MAX_HOSTS = 10;
const LARGE_BATCH_BYTES = 10 * 1024 * 1024 * 1024;

function taskId(hostId: string, file: File, index: number): string {
  return `${hostId}:${index}:${file.name}:${file.size}:${file.lastModified}`;
}

function statusTextKey(status: UploadTaskStatus): string {
  switch (status) {
    case 'queued': return 'terminal.files.batchStatusQueued';
    case 'creating-dir': return 'terminal.files.batchStatusCreatingDir';
    case 'uploading': return 'terminal.files.batchStatusUploading';
    case 'processing': return 'terminal.files.batchStatusProcessing';
    case 'done': return 'terminal.files.batchStatusDone';
    case 'failed': return 'terminal.files.batchStatusFailed';
    case 'canceled': return 'terminal.files.batchStatusCanceled';
  }
}

function formatSize(bytes: number): string {
  if (!bytes) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const index = Math.min(units.length - 1, Math.floor(Math.log(bytes) / Math.log(1024)));
  return `${parseFloat((bytes / 1024 ** index).toFixed(2))} ${units[index]}`;
}

export default function BatchUploadModal({
  open,
  onClose,
  hosts,
  defaultDir,
  onCompleted,
}: BatchUploadModalProps) {
  const { t } = useTranslation();
  const fileInputRef = useRef<HTMLInputElement>(null);
  const wasOpen = useRef(false);
  const cancelledRef = useRef(false);
  const abortControllersRef = useRef<Set<AbortController>>(new Set());

  const [files, setFiles] = useState<File[]>([]);
  const [targetDir, setTargetDir] = useState(defaultDir || '/');
  const [autoCreate, setAutoCreate] = useState(true);
  const [selectedHostIds, setSelectedHostIds] = useState<Set<string>>(() => new Set());
  const [tasks, setTasks] = useState<UploadTask[]>([]);
  const [running, setRunning] = useState(false);

  useEffect(() => () => {
    cancelledRef.current = true;
    abortControllersRef.current.forEach(controller => controller.abort());
  }, []);

  useEffect(() => {
    if (open && !wasOpen.current) {
      const onlineHosts = hosts.filter(host => host.online);
      setFiles([]);
      setTargetDir(defaultDir || '/');
      setAutoCreate(true);
      setSelectedHostIds(
        onlineHosts.length === 1 ? new Set([onlineHosts[0].id]) : new Set(),
      );
      setTasks([]);
      setRunning(false);
      cancelledRef.current = false;
    }
    wasOpen.current = open;
  }, [defaultDir, hosts, open]);

  const selectedHosts = useMemo(
    () => hosts.filter(host => selectedHostIds.has(host.id)),
    [hosts, selectedHostIds],
  );
  const totalBytes = useMemo(
    () => files.reduce((total, file) => total + file.size, 0) * selectedHosts.length,
    [files, selectedHosts.length],
  );
  const doneTasks = tasks.filter(task => task.status === 'done').length;
  const failedTasks = tasks.filter(task => task.status === 'failed');
  const taskTotal = tasks.length;

  const updateTask = (id: string, patch: Partial<UploadTask>) => {
    setTasks(previous => previous.map(task => task.id === id ? { ...task, ...patch } : task));
  };

  const setHostStatus = (hostTasks: UploadTask[], status: UploadTaskStatus, error?: string) => {
    setTasks(previous => previous.map(task =>
      hostTasks.some(candidate => candidate.id === task.id)
        ? { ...task, status, error }
        : task
    ));
  };

  const executeTasks = async (toRun: UploadTask[]): Promise<number> => {
    let failed = 0;
    const byHost = new Map<string, UploadTask[]>();
    for (const task of toRun) {
      const list = byHost.get(task.hostId) ?? [];
      list.push(task);
      byHost.set(task.hostId, list);
    }

    const groups = [...byHost.values()];
    let nextGroup = 0;

    const runGroup = async (hostTasks: UploadTask[]) => {
      if (cancelledRef.current) {
        setHostStatus(hostTasks, 'canceled');
        return;
      }
      const hostId = hostTasks[0].hostId;
      const dir = hostTasks[0].targetDir;

      setHostStatus(hostTasks, 'creating-dir');
      try {
        if (autoCreate) {
          await createRemoteDirectory(hostId, dir);
        } else {
          await listRemoteFiles(hostId, dir);
        }
      } catch (error) {
        failed += hostTasks.length;
        setHostStatus(hostTasks, 'failed', error instanceof Error ? error.message : String(error));
        return;
      }

      for (const task of hostTasks) {
        if (cancelledRef.current) {
          setHostStatus([task], 'canceled');
          continue;
        }
        updateTask(task.id, { status: 'uploading', progress: 0, error: undefined });
        const controller = new AbortController();
        abortControllersRef.current.add(controller);
        try {
          await uploadFileToHost(task.hostId, task.targetDir, task.file, {
            signal: controller.signal,
            onProgress: percent => updateTask(task.id, {
              progress: percent,
              status: percent >= 100 ? 'processing' : 'uploading',
            }),
          });
          updateTask(task.id, { status: 'done', progress: 100 });
        } catch (error) {
          if (!cancelledRef.current) failed += 1;
          updateTask(task.id, {
            status: cancelledRef.current ? 'canceled' : 'failed',
            error: error instanceof Error ? error.message : String(error),
          });
        } finally {
          abortControllersRef.current.delete(controller);
        }
      }
    };

    const worker = async () => {
      while (!cancelledRef.current) {
        const index = nextGroup++;
        if (index >= groups.length) return;
        await runGroup(groups[index]);
      }
    };

    await Promise.all(Array.from({ length: Math.min(2, groups.length) }, () => worker()));
    return failed;
  };

  const beginUpload = async (toRunOverride?: UploadTask[]) => {
    if (running) return;
    if (files.length === 0 || selectedHosts.length === 0 || !targetDir.trim()) {
      void message.warning(t('terminal.files.batchUploadMissing'));
      return;
    }
    if (files.length > MAX_FILES || selectedHosts.length > MAX_HOSTS) {
      void message.warning(t('terminal.files.batchUploadTooMany'));
      return;
    }

    const toRun = toRunOverride ?? selectedHosts.flatMap(host =>
      files.map((file, index) => ({
        id: taskId(host.id, file, index),
        hostId: host.id,
        hostLabel: host.label,
        file,
        targetDir: targetDir.trim(),
        status: 'queued' as const,
        progress: 0,
      })),
    );
    if (toRunOverride) {
      setTasks(previous => previous.map(task => {
        const retry = toRun.find(candidate => candidate.id === task.id);
        return retry ? { ...task, status: 'queued', progress: 0, error: undefined } : task;
      }));
    } else {
      setTasks(toRun);
    }

    cancelledRef.current = false;
    setRunning(true);
    if (!toRunOverride && totalBytes > LARGE_BATCH_BYTES) {
      const confirmed = await new Promise<boolean>(resolve => {
        Modal.confirm({
          title: t('terminal.files.batchUploadLargeTitle'),
          content: t('terminal.files.batchUploadLargeConfirm', {
            count: toRun.length,
            size: formatSize(totalBytes),
          }),
          okText: t('terminal.files.start'),
          cancelText: t('common.cancel'),
          onOk: () => resolve(true),
          onCancel: () => resolve(false),
        });
      });
      if (!confirmed || cancelledRef.current) {
        setRunning(false);
        setTasks([]);
        return;
      }
    }

    const failed = await executeTasks(toRun);
    setRunning(false);
    if (!cancelledRef.current) {
      onCompleted([...new Set(selectedHosts.map(host => host.id))]);
      if (failed === 0) void message.success(t('terminal.files.batchUploadDone'));
      else void message.warning(t('terminal.files.batchUploadPartial', { failed }));
    }
  };

  const handleStop = () => {
    cancelledRef.current = true;
    abortControllersRef.current.forEach(controller => controller.abort());
    setTasks(previous => previous.map(task =>
      task.status === 'queued' || task.status === 'creating-dir'
        ? { ...task, status: 'canceled' }
        : task
    ));
  };

  const handleRetry = () => {
    const retry = failedTasks.map(task => ({ ...task, status: 'queued' as const, progress: 0, error: undefined }));
    if (retry.length > 0) void beginUpload(retry);
  };

  const handleClose = () => {
    if (!running) {
      onClose();
      return;
    }
    Modal.confirm({
      title: t('terminal.files.batchUploadCloseTitle'),
      content: t('terminal.files.batchUploadCloseConfirm'),
      okText: t('terminal.files.stop'),
      cancelText: t('common.cancel'),
      okButtonProps: { danger: true },
      onOk: () => {
        cancelledRef.current = true;
        abortControllersRef.current.forEach(controller => controller.abort());
        setRunning(false);
        onClose();
      },
    });
  };

  const pickFiles = () => fileInputRef.current?.click();
  const onFilesPicked = (event: React.ChangeEvent<HTMLInputElement>) => {
    const picked = Array.from(event.target.files ?? []);
    if (picked.length > 0) {
      if (files.length + picked.length > MAX_FILES) {
        void message.warning(t('terminal.files.batchUploadTooMany'));
      }
      setFiles(previous => [...previous, ...picked].slice(0, MAX_FILES));
      setTasks([]);
    }
    event.target.value = '';
  };

  const toggleHost = (id: string, checked: boolean) => {
    setSelectedHostIds(previous => {
      const next = new Set(previous);
      if (checked) next.add(id);
      else next.delete(id);
      return next;
    });
    setTasks([]);
  };

  const footer = running ? (
    <Space wrap>
      <Button onClick={handleClose}>{t('common.cancel')}</Button>
      <Button danger onClick={handleStop}>{t('terminal.files.stop')}</Button>
    </Space>
  ) : (
    <Space wrap>
      {failedTasks.length > 0 && (
        <Button onClick={handleRetry}>{t('terminal.files.retry')}</Button>
      )}
      <Button onClick={handleClose}>{t('common.close')}</Button>
      <Button
        type="primary"
        onClick={() => void beginUpload()}
        disabled={files.length === 0 || selectedHosts.length === 0 || !targetDir.trim()}
      >
        {t('terminal.files.start')}
      </Button>
    </Space>
  );

  return (
    <Modal
      open={open}
      title={t('terminal.files.batchUploadTitle')}
      onCancel={handleClose}
      footer={footer}
      width="min(720px, calc(100vw - 24px))"
      destroyOnHidden
      className="batch-upload-modal"
      styles={{ footer: { display: 'flex', flexWrap: 'wrap', gap: 8, justifyContent: 'flex-end' } }}
    >
      <div className="batch-upload-body">
        <div className="batch-upload-section">
          <Typography.Text strong>{t('terminal.files.batchFiles')}</Typography.Text>
          <div className="batch-upload-file-picker">
            <input
              ref={fileInputRef}
              type="file"
              multiple
              className="batch-upload-input"
              onChange={onFilesPicked}
            />
            <Button icon={<UploadOutlined />} disabled={running} onClick={pickFiles}>
              {t('terminal.files.batchChooseFiles')}
            </Button>
            <Typography.Text type="secondary">
              {t('terminal.files.batchFileSummary', { count: files.length, size: formatSize(files.reduce((sum, file) => sum + file.size, 0)) })}
            </Typography.Text>
          </div>
          {files.length > 0 && (
            <div className="batch-upload-file-list">
              {files.map((file, index) => (
                <Tag key={`${file.name}-${file.lastModified}-${index}`} className="batch-upload-file-tag" closable={!running}
                  onClose={() => {
                    setFiles(previous => previous.filter((_, itemIndex) => itemIndex !== index));
                    setTasks([]);
                  }}>
                  <span className="batch-upload-file-name" title={file.name}>{file.name}</span>
                  <span className="batch-upload-file-size">{formatSize(file.size)}</span>
                </Tag>
              ))}
            </div>
          )}
        </div>

        <div className="batch-upload-section">
          <Typography.Text strong>{t('terminal.files.batchTargetDir')}</Typography.Text>
          <Input
            value={targetDir}
            onChange={event => {
              setTargetDir(event.target.value);
              if (!running) setTasks([]);
            }}
            disabled={running}
            placeholder={t('terminal.files.batchTargetDirPlaceholder')}
            aria-label={t('terminal.files.batchTargetDir')}
          />
          <Checkbox checked={autoCreate} disabled={running} onChange={event => setAutoCreate(event.target.checked)}>
            {t('terminal.files.batchAutoCreate')}
          </Checkbox>
        </div>

        <div className="batch-upload-section">
          <div className="batch-upload-host-head">
            <Typography.Text strong>{t('terminal.files.batchHosts')}</Typography.Text>
            <Button
              size="small"
              type="link"
              disabled={hosts.filter(host => host.online).length === 0}
              onClick={() => {
                const online = hosts.filter(host => host.online);
                setSelectedHostIds(
                  selectedHostIds.size === online.length
                    ? new Set()
                    : new Set(online.map(host => host.id)),
                );
                setTasks([]);
              }}
            >
              {selectedHostIds.size === hosts.filter(host => host.online).length
                ? t('terminal.files.batchClearHosts')
                : t('terminal.files.batchSelectAllHosts')}
            </Button>
          </div>
          {hosts.length === 0 ? (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('terminal.files.batchNoHosts')} />
          ) : (
            <div className="batch-upload-host-list">
              {hosts.map(host => (
                <label key={host.id} className={`batch-upload-host${host.online ? '' : ' is-offline'}`}>
                  <Checkbox
                    checked={selectedHostIds.has(host.id)}
                    disabled={!host.online || running}
                    onChange={event => toggleHost(host.id, event.target.checked)}
                  />
                  <span className="batch-upload-host-copy">
                    <span className="batch-upload-host-name" title={host.label}>{host.label}</span>
                    <span className="batch-upload-host-meta">
                      {host.online ? t('terminal.files.batchHostOnline') : t('terminal.files.batchHostOffline')}
                    </span>
                  </span>
                </label>
              ))}
            </div>
          )}
        </div>

        {taskTotal > 0 && (
          <div className="batch-upload-section">
            <div className="batch-upload-progress-head">
              <Typography.Text strong>
                {t('terminal.files.batchProgress', { done: doneTasks, total: taskTotal })}
              </Typography.Text>
              {failedTasks.length > 0 && <Tag color="error">{failedTasks.length}</Tag>}
            </div>
            <div className="batch-upload-task-list">
              {[...new Set(tasks.map(task => task.hostId))].map(hostId => {
                const hostTasks = tasks.filter(task => task.hostId === hostId);
                const hostDone = hostTasks.filter(task => task.status === 'done').length;
                return (
                  <div key={hostId} className="batch-upload-host-tasks">
                    <div className="batch-upload-host-task-head">
                      <strong>{hostTasks[0]?.hostLabel ?? hostId}</strong>
                      <span>{hostDone}/{hostTasks.length}</span>
                    </div>
                    {hostTasks.map(task => (
                      <div key={task.id} className="batch-upload-task">
                        <Tooltip title={task.file.name}>
                          <span className="batch-upload-task-name">{task.file.name}</span>
                        </Tooltip>
                        <Progress
                          percent={task.progress}
                          size="small"
                          status={task.status === 'failed' ? 'exception' : task.status === 'done' ? 'success' : 'active'}
                          showInfo={false}
                          className="batch-upload-task-progress"
                        />
                        <span
                          className={`batch-upload-task-status is-${task.status}`}
                          title={task.error ?? t(statusTextKey(task.status))}
                        >
                          {task.error ? t('terminal.files.batchStatusFailed') : t(statusTextKey(task.status))}
                        </span>
                      </div>
                    ))}
                  </div>
                );
              })}
            </div>
          </div>
        )}

        {totalBytes > 0 && (
          <Alert
            type={totalBytes > LARGE_BATCH_BYTES ? 'warning' : 'info'}
            showIcon
            title={t('terminal.files.batchTotalHint', {
              tasks: files.length * selectedHosts.length,
              size: formatSize(totalBytes),
            })}
          />
        )}
      </div>
    </Modal>
  );
}
