import { useEffect, useState, useSyncExternalStore } from 'react';
import { Button, Spin, Tag, Typography } from 'antd';
import { CaretRightOutlined, DesktopOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { getTaskDetail } from '../../../api/task';
import type { TaskDetail } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { parseCollectorApprovalName } from './collectorApprovalName';

type ReviewProps = {
  taskId: string;
  sessionId?: string | null;
  name: string;
  loading: boolean;
  onApprove: (taskId: string) => void;
  onReject: (taskId: string) => void;
  compact?: boolean;
};

function signedDetails(taskId: string, detail?: TaskDetail) {
  const confirmation = detail?.confirmation;
  if (detail?.task?.id !== taskId || confirmation?.confirmable !== true) return null;
  const { scriptPreview, targets, timeoutSeconds } = confirmation;
  if (typeof scriptPreview !== 'string' || !scriptPreview.trim() || !Array.isArray(targets) || !targets.length
    || targets.some(target => typeof target?.agentId !== 'string' || !target.agentId.trim()
      || !Number.isSafeInteger(target.generation) || target.generation <= 0)
    || new Set(targets.map(target => target.agentId)).size !== targets.length) return null;
  return { scriptPreview, targets, timeoutSeconds };
}

/** Each pending card must display its own signed review before offering approval. */
export default function CollectorApprovalReview(props: ReviewProps) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  return <Review key={JSON.stringify([epoch, props.sessionId, props.taskId])} {...props} epoch={epoch} />;
}

function Review({ taskId, name, loading, onApprove, onReject, compact, epoch }: ReviewProps & { epoch: number }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [revision, setRevision] = useState(0);
  const [result, setResult] = useState<{ revision: number; detail?: TaskDetail }>();

  useEffect(() => {
    if (!open) return;
    let active = true;
    const read = async () => {
      let detail: TaskDetail | undefined;
      try {
        const response = await getTaskDetail(taskId);
        if (response.code === 200 && response.data?.task?.id === taskId) detail = response.data;
      } catch {
        // Leave the review unavailable and let the user reread it.
      }
      if (active && getSessionEpoch() === epoch) setResult({ revision, detail });
    };
    if (getSessionEpoch() === epoch) void read();
    return () => { active = false; };
  }, [epoch, open, revision, taskId]);

  const current = open && result?.revision === revision ? result : undefined;
  const details = signedDetails(taskId, current?.detail);
  const schedule = parseCollectorApprovalName(name) ?? parseCollectorApprovalName(current?.detail?.task.name);
  const ruleName = schedule?.ruleName ?? name;
  const size = compact ? 'small' : undefined;
  return <div className="workspace-collector-review" data-approval-details-task-id={taskId}>
    {ruleName && <strong>{maskChatSecrets(ruleName)}</strong>}
    {schedule && <div>{t('aiOps.planView.frequency', { seconds: schedule.seconds })}</div>}
    <button type="button" className="workspace-disclosure workspace-approval-details-toggle"
      aria-expanded={open} onClick={() => {
        if (!open) setRevision(previous => previous + 1);
        setOpen(!open);
      }}>
      <CaretRightOutlined aria-hidden="true" className="workspace-disclosure-caret" rotate={open ? 90 : 0} />
      {t('approval.col.scriptContent')}
    </button>
    {open && <div className="workspace-approval-details-body">
      {!current ? <Spin size="small" /> : <>
        {details ? <>
          <div className="workspace-approval-details-meta">
            <span>{t('aiOps.hosts')}:</span>
            {details.targets.map(target => <Tag key={target.agentId} className="workspace-collector-target" icon={<DesktopOutlined />}>
              <code>{maskChatSecrets(target.agentId)}</code> {t('approval.targetGeneration', { generation: target.generation })}
            </Tag>)}
            {details.timeoutSeconds != null && <span>{t('approval.timeout')}: {details.timeoutSeconds}s</span>}
          </div>
          <pre className="workspace-approval-script-pre">{maskChatSecrets(details.scriptPreview)}</pre>
        </> : <Typography.Text type="danger" role="status">
          {t(current.detail ? 'task.confirmation.unavailable' : 'task.detailLoadFailed')}
        </Typography.Text>}
        <Button type="link" size="small" onClick={() => setRevision(previous => previous + 1)}>
          {t(current.detail ? 'common.refresh' : 'common.retry')}
        </Button>
      </>}
    </div>}
    <Typography.Text type="secondary">
      {t(details ? 'aiOps.planView.collectorApprovalScope' : 'aiOps.collectorReviewHint')}
    </Typography.Text>
    <div className="ops-chat-actions">
      <Button size={size} type="primary" loading={loading} disabled={!details} onClick={() => {
        if (details && getSessionEpoch() === epoch) onApprove(taskId);
      }}>{t('aiOps.planView.approveCollector')}</Button>
      <Button size={size} danger loading={loading} onClick={() => {
        if (getSessionEpoch() === epoch) onReject(taskId);
      }}>{t('workspace.reject')}</Button>
    </div>
  </div>;
}
