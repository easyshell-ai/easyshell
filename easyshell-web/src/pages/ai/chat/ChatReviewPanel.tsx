import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Descriptions, Drawer, Input, Space, Spin, Tag, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { decideChatReview, getChatReview, type ChatReview, type ReviewTask } from '../../../api/workspaceAutomation';
import { formatTime } from '../../../utils/format';
import { maskChatSecrets } from '../../../utils/chatDisplay';

function stateTone(state: string) {
  return state === 'SUCCESS' || state === 'COMPLETED' ? 'green'
    : state === 'FAILED' || state === 'MISSING' ? 'red'
      : state === 'UNKNOWN' || state === 'PARTIAL' ? 'orange'
        : state === 'RUNNING' ? 'blue' : 'default';
}

function TaskCard({ task, onOpen }: { task: ReviewTask; onOpen: () => void }) {
  const { t } = useTranslation();
  return <div className="review-task-card">
    <div className="review-task-head">
      <div>
        <Typography.Text strong>{task.name || task.taskId}</Typography.Text>
        <div className="review-task-id">{task.taskId}</div>
      </div>
      <Tag color={stateTone(task.state)}>{task.state}</Tag>
    </div>
    <div className="review-task-counts">
      {t('workspace.review.taskCounts', { defaultValue: '成功 {{success}} · 失败 {{failed}} · 总数 {{total}}',
        success: task.success, failed: task.failed, total: task.total })}
      <Button type="link" size="small" onClick={onOpen}>{t('workspace.review.openTask', { defaultValue: '打开任务详情' })}</Button>
    </div>
    {task.scriptPreview && <details className="review-details">
      <summary>{t('workspace.review.script', { defaultValue: '查看执行的脚本' })}</summary>
      <pre>{maskChatSecrets(task.scriptPreview)}</pre>
    </details>}
    {!!task.hosts.length && <div className="review-host-list">
      {task.hosts.map(host => <details className="review-host-row" key={`${task.taskId}:${host.agentId}`}>
        <summary>
          <code>{host.agentId}</code>
          <Tag color={stateTone(host.status)}>{host.status}</Tag>
          {host.exitCode != null && <span>exit {host.exitCode}</span>}
        </summary>
        <pre>{maskChatSecrets(host.output || t('workspace.review.noHostOutput', { defaultValue: '没有输出' }))}</pre>
      </details>)}
    </div>}
  </div>;
}

export default function ChatReviewPanel({ open, onClose, sessionId }: {
  open: boolean;
  onClose: () => void;
  sessionId?: string | null;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [review, setReview] = useState<ChatReview | null>(null);
  const [loading, setLoading] = useState(false);
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);

  const refresh = useCallback(async () => {
    if (!sessionId) { setReview(null); return; }
    setLoading(true);
    try {
      const response = await getChatReview(sessionId);
      if (response.code === 200) { setReview(response.data); setNote(response.data?.note || ''); }
    } catch {
      message.error(t('workspace.review.loadFailed', { defaultValue: '执行结果加载失败' }));
    } finally { setLoading(false); }
  }, [sessionId, t]);

  useEffect(() => { if (open) void refresh(); }, [open, refresh]);

  const decide = async (state: 'ACCEPTED' | 'NEEDS_ACTION') => {
    if (!sessionId || !review) return;
    setBusy(true);
    try {
      const response = await decideChatReview(sessionId, review.manifestHash, state, note);
      if (response.code !== 200) throw new Error(response.message);
      setReview(response.data);
      message.success(t('workspace.review.saved', { defaultValue: '人工结论已记录' }));
    } catch (error) {
      message.error((error as Error).message || t('workspace.review.saveFailed', { defaultValue: '保存失败，证据可能已更新' }));
    } finally { setBusy(false); }
  };

  const tasks = review?.tasks || [];
  return <Drawer title={t('workspace.review.title', { defaultValue: '执行结果' })} open={open} onClose={onClose}
    width="min(720px, 100vw)" destroyOnClose={false}>
    <Spin spinning={loading}>
      <p className="review-intro">{t('workspace.review.when', {
        defaultValue: '这里汇总本次会话实际执行的主机任务和结果。适合在运维执行后核对哪些主机成功、哪些失败、是否部分成功；普通问答不需要查看。',
      })}</p>
      {!sessionId ? <Alert type="info" title={t('workspace.goal.noSession', { defaultValue: '请先打开或创建会话' })} />
        : !review ? <Alert type="info" title={t('workspace.review.empty', { defaultValue: '暂无执行结果' })} /> : <>
          <Alert type={review.outdated ? 'warning' : review.reviewState === 'NEEDS_ACTION' ? 'error' : 'info'} showIcon
            title={review.outdated
              ? t('workspace.review.outdated', { defaultValue: '结果已变化，原人工结论已过期' })
              : review.reviewState === 'ACCEPTED'
                ? t('workspace.review.accepted', { defaultValue: '已记录：人工核对通过' })
                : review.reviewState === 'NEEDS_ACTION'
                  ? t('workspace.review.needsAction', { defaultValue: '已记录：需要后续处理' })
                  : t('workspace.review.pending', { defaultValue: '尚未记录人工结论' })}
            description={t('workspace.review.aiNotice', {
              defaultValue: '人工结论只记录你是否看过这些结果，不会修改任务状态，也不会重新执行。修复或重试需要新建任务。',
            })} />

          <div className="review-run-summary">
            <div><strong>{t('workspace.review.latestRun', { defaultValue: '最近运行' })}</strong>
              <Tag color={stateTone(review.latestRunStatus || '')}>{review.latestRunStatus || 'NONE'}</Tag>
            </div>
            {review.runContent && <details className="review-details">
              <summary>{t('workspace.review.runContent', { defaultValue: '查看 AI 总结' })}</summary>
              <pre>{maskChatSecrets(review.runContent)}</pre>
            </details>}
          </div>

          {!tasks.length
            ? <Alert className="review-no-task" type="info" showIcon
              title={t('workspace.review.noTasks', { defaultValue: '本次会话没有主机任务，只有对话。普通问答不需要人工核对。' })} />
            : <>
              <div className="review-task-list-title">{t('workspace.review.tasks', { defaultValue: '主机任务' })}<Tag>{tasks.length}</Tag></div>
              {tasks.map(task => <TaskCard key={task.taskId} task={task}
                onOpen={() => { onClose(); navigate(`/task?taskId=${encodeURIComponent(task.taskId)}`); }} />)}
              <div className="review-decision">
                <div className="review-decision-title">{t('workspace.review.decision', { defaultValue: '人工核对' })}</div>
                <p>{t('workspace.review.decisionHint', {
                  defaultValue: '“记录为已核对”表示你已看过当前结果；“标记需要处理”只是留下待办标记。两者都不会改变任务结果或重新执行。',
                })}</p>
                <Input.TextArea rows={2} value={note} onChange={event => setNote(event.target.value)}
                  placeholder={t('workspace.review.notePlaceholder', { defaultValue: '可选：记录人工核对意见' })} />
                <Space style={{ marginTop: 10 }} wrap>
                  <Button type="primary" loading={busy} disabled={review.outdated} onClick={() => void decide('ACCEPTED')}>
                    {t('workspace.review.accept', { defaultValue: '记录为已核对' })}
                  </Button>
                  <Button danger loading={busy} disabled={review.outdated} onClick={() => void decide('NEEDS_ACTION')}>
                    {t('workspace.review.needsActionButton', { defaultValue: '标记需要处理' })}
                  </Button>
                  <Button onClick={() => void refresh()}>{t('common.refresh')}</Button>
                </Space>
              </div>
            </>}

          <details className="review-audit">
            <summary>{t('workspace.review.audit', { defaultValue: '审计信息' })}</summary>
            <Descriptions size="small" column={1} style={{ marginTop: 8 }}>
              <Descriptions.Item label={t('workspace.review.run', { defaultValue: '运行 ID' })}>
                {review.latestRunId || '-'}
              </Descriptions.Item>
              <Descriptions.Item label={t('workspace.review.hash', { defaultValue: '证据哈希' })}>
                <Typography.Text code copyable>{review.manifestHash}</Typography.Text>
              </Descriptions.Item>
              <Descriptions.Item label={t('workspace.review.reviewedAt', { defaultValue: '人工记录时间' })}>
                {review.reviewedAt ? formatTime(review.reviewedAt) : '-'}
              </Descriptions.Item>
            </Descriptions>
          </details>
        </>}
    </Spin>
  </Drawer>;
}
