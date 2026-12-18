import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Checkbox,
  Empty,
  Input,
  Modal,
  Radio,
  Select,
  Space,
  Typography,
  message,
} from 'antd';
import { SendOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { transferFile, type TransferConflictPolicy } from '../../../api/files';
import type { FileTransferSelection } from '../types';

export interface TransferTargetHost {
  id: string;
  label: string;
  path: string;
  online: boolean;
}

interface TransferModalProps {
  open: boolean;
  source: FileTransferSelection | null;
  targets: TransferTargetHost[];
  onClose: () => void;
  onCompleted: (targetAgentId: string) => void;
}

type TransferItemStatus = 'queued' | 'running' | 'done' | 'skipped' | 'failed' | 'canceled';

interface TransferItem {
  id: string;
  name: string;
  status: TransferItemStatus;
  error?: string;
}

function statusKey(status: TransferItemStatus): string {
  switch (status) {
    case 'queued': return 'terminal.files.transferStatusQueued';
    case 'running': return 'terminal.files.transferStatusRunning';
    case 'done': return 'terminal.files.transferStatusDone';
    case 'skipped': return 'terminal.files.transferStatusSkipped';
    case 'failed': return 'terminal.files.transferStatusFailed';
    case 'canceled': return 'terminal.files.transferStatusCanceled';
  }
}

export default function TransferModal({
  open,
  source,
  targets,
  onClose,
  onCompleted,
}: TransferModalProps) {
  const { t } = useTranslation();
  const wasOpen = useRef(false);
  const cancelledRef = useRef(false);
  const abortRef = useRef<AbortController | null>(null);

  const [targetId, setTargetId] = useState<string | undefined>();
  const [targetPath, setTargetPath] = useState('/');
  const [autoCreate, setAutoCreate] = useState(true);
  const [conflictPolicy, setConflictPolicy] = useState<TransferConflictPolicy>('rename');
  const [items, setItems] = useState<TransferItem[]>([]);
  const [running, setRunning] = useState(false);

  const selectedTarget = useMemo(
    () => targets.find(target => target.id === targetId),
    [targetId, targets],
  );

  useEffect(() => () => {
    cancelledRef.current = true;
    abortRef.current?.abort();
  }, []);

  useEffect(() => {
    if (!open || wasOpen.current) {
      wasOpen.current = open;
      return;
    }
    wasOpen.current = true;
    const first = targets.find(target => target.online);
    setTargetId(first?.id);
    setTargetPath(first?.path || '/');
    setAutoCreate(true);
    setConflictPolicy('rename');
    setItems((source?.files ?? []).map((file, index) => ({
      id: `${index}:${file.path}`,
      name: file.name,
      status: 'queued',
    })));
    setRunning(false);
    cancelledRef.current = false;
  }, [open, source, targets]);

  const updateItem = (id: string, patch: Partial<TransferItem>) => {
    setItems(previous => previous.map(item => item.id === id ? { ...item, ...patch } : item));
  };

  const beginTransfer = async () => {
    if (!source || !targetId || !targetPath.trim() || running) return;
    cancelledRef.current = false;
    setRunning(true);
    setItems(previous => previous.map(item => ({ ...item, status: 'queued', error: undefined })));

    const target = targets.find(item => item.id === targetId);
    if (!target?.online) {
      setRunning(false);
      void message.error(t('terminal.files.transferTargetOffline'));
      return;
    }

    let done = 0;
    let failed = 0;
    for (const file of source.files) {
      if (cancelledRef.current) break;
      updateItem(`${source.files.indexOf(file)}:${file.path}`, { status: 'running' });
      const controller = new AbortController();
      abortRef.current = controller;
      try {
        const result = await transferFile({
          sourceAgentId: source.sourceAgentId,
          targetAgentId: targetId,
          sourcePath: file.path,
          targetPath: targetPath.trim(),
          conflictPolicy,
          createTargetDir: autoCreate,
        }, controller.signal);
        if (cancelledRef.current) {
          updateItem(`${source.files.indexOf(file)}:${file.path}`, { status: 'canceled' });
        } else {
          updateItem(`${source.files.indexOf(file)}:${file.path}`, {
            status: result.skipped ? 'skipped' : 'done',
          });
          if (!result.skipped) done += 1;
        }
      } catch (error) {
        if (cancelledRef.current) {
          updateItem(`${source.files.indexOf(file)}:${file.path}`, { status: 'canceled' });
        } else {
          failed += 1;
          updateItem(`${source.files.indexOf(file)}:${file.path}`, {
            status: 'failed',
            error: error instanceof Error ? error.message : String(error),
          });
        }
      } finally {
        abortRef.current = null;
      }
    }

    setItems(previous => previous.map(item =>
      item.status === 'queued' ? { ...item, status: 'canceled' } : item
    ));
    setRunning(false);
    if (!cancelledRef.current && done + failed > 0) {
      onCompleted(targetId);
      if (failed === 0) void message.success(t('terminal.files.transferDone'));
      else void message.warning(t('terminal.files.transferPartial', { failed }));
    }
  };

  const stop = () => {
    cancelledRef.current = true;
    abortRef.current?.abort();
    setItems(previous => previous.map(item =>
      item.status === 'queued' || item.status === 'running'
        ? { ...item, status: 'canceled' }
        : item
    ));
  };

  const close = () => {
    if (!running) {
      onClose();
      return;
    }
    Modal.confirm({
      title: t('terminal.files.transferCloseTitle'),
      content: t('terminal.files.transferCloseConfirm'),
      okText: t('terminal.files.stop'),
      cancelText: t('common.cancel'),
      okButtonProps: { danger: true },
      onOk: () => {
        stop();
        setRunning(false);
        onClose();
      },
    });
  };

  const footer = running ? (
    <Space wrap>
      <Button onClick={close}>{t('common.cancel')}</Button>
      <Button danger onClick={stop}>{t('terminal.files.stop')}</Button>
    </Space>
  ) : (
    <Space wrap>
      <Button onClick={close}>{t('common.close')}</Button>
      <Button
        type="primary"
        icon={<SendOutlined />}
        disabled={!targetId || !targetPath.trim() || !selectedTarget?.online}
        onClick={() => void beginTransfer()}
      >
        {t('terminal.files.start')}
      </Button>
    </Space>
  );

  return (
    <Modal
      open={open}
      title={t('terminal.files.transferTitle')}
      onCancel={close}
      footer={footer}
      width={640}
      destroyOnHidden
      className="transfer-modal"
      styles={{ footer: { display: 'flex', flexWrap: 'wrap', gap: 8, justifyContent: 'flex-end' } }}
    >
      <div className="transfer-body">
        <Alert
          type="info"
          showIcon
          title={source?.sourceHostLabel
            ? t('terminal.files.transferSourceHint', { host: source.sourceHostLabel, count: source?.files.length ?? 0 })
            : undefined}
        />

        <div className="transfer-section">
          <Typography.Text strong>{t('terminal.files.transferTargetHost')}</Typography.Text>
          {targets.length === 0 ? (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('terminal.files.transferNoTarget')} />
          ) : (
            <Select
              value={targetId}
              onChange={value => {
                setTargetId(value);
                const target = targets.find(item => item.id === value);
                setTargetPath(target?.path || '/');
              }}
              disabled={running}
              className="transfer-control"
              aria-label={t('terminal.files.transferTargetHost')}
              options={targets.map(target => ({
                value: target.id,
                label: `${target.label}${target.online ? '' : ` · ${t('terminal.files.batchHostOffline')}`}`,
                disabled: !target.online,
              }))}
              placeholder={t('terminal.files.transferTargetHost')}
            />
          )}
        </div>

        <div className="transfer-section">
          <Typography.Text strong>{t('terminal.files.transferTargetPath')}</Typography.Text>
          <Input
            value={targetPath}
            onChange={event => setTargetPath(event.target.value)}
            disabled={running}
            placeholder={t('terminal.files.batchTargetDirPlaceholder')}
            aria-label={t('terminal.files.transferTargetPath')}
          />
          <Checkbox
            checked={autoCreate}
            disabled={running}
            onChange={event => setAutoCreate(event.target.checked)}
          >
            {t('terminal.files.batchAutoCreate')}
          </Checkbox>
        </div>

        <div className="transfer-section">
          <Typography.Text strong>{t('terminal.files.transferConflict')}</Typography.Text>
          <Radio.Group
            value={conflictPolicy}
            onChange={event => setConflictPolicy(event.target.value)}
            disabled={running}
            className="transfer-conflict"
          >
            <Radio value="rename">{t('terminal.files.transferConflictRename')}</Radio>
            <Radio value="skip">{t('terminal.files.transferConflictSkip')}</Radio>
            <Radio value="overwrite">{t('terminal.files.transferConflictOverwrite')}</Radio>
          </Radio.Group>
        </div>

        <div className="transfer-section">
          <Typography.Text strong>
            {t('terminal.files.transferProgress', {
              done: items.filter(item => item.status === 'done').length,
              total: items.length,
            })}
          </Typography.Text>
          <div className="transfer-item-list">
            {(source?.files ?? []).map((file, index) => {
              const item = items.find(candidate => candidate.id === `${index}:${file.path}`);
              return (
                <div key={`${index}:${file.path}`} className="transfer-item">
                  <span className="transfer-item-name" title={file.name}>{file.name}</span>
                  <span
                    className={`transfer-item-status is-${item?.status ?? 'queued'}`}
                    title={item?.error ?? t(statusKey(item?.status ?? 'queued'))}
                  >
                    {item?.error ? t('terminal.files.transferStatusFailed') : t(statusKey(item?.status ?? 'queued'))}
                  </span>
                </div>
              );
            })}
          </div>
        </div>
      </div>
    </Modal>
  );
}
