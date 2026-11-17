import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Descriptions, Drawer, Input, Space, Spin, Tag, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { decideChatReview, getChatReview, type ChatReview } from '../../../api/workspaceAutomation';
import { formatTime } from '../../../utils/format';

export default function ChatReviewPanel({ open, onClose, sessionId }: {
  open: boolean;
  onClose: () => void;
  sessionId?: string | null;
}) {
  const { t } = useTranslation();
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
      message.error(t('workspace.review.loadFailed', { defaultValue: '结果审阅加载失败' }));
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
      message.success(t('workspace.review.saved', { defaultValue: '审阅结论已保存' }));
    } catch (error) {
      message.error((error as Error).message || t('workspace.review.saveFailed', { defaultValue: '审阅保存失败，证据可能已更新' }));
    } finally { setBusy(false); }
  };

  return <Drawer title={t('workspace.review.title', { defaultValue: '核对结果' })} open={open} onClose={onClose}
    width="min(680px, 100vw)" destroyOnClose={false}>
    <Spin spinning={loading}>
      <p className="review-intro">{t('workspace.review.when', { defaultValue: '什么时候用：完成一次运维执行或分析后，想核对证据、任务状态和部分失败，再做人工确认时。普通聊天不需要。' })}</p>
      {!sessionId ? <Alert type="info" title={t('workspace.goal.noSession', { defaultValue: '请先打开或创建会话' })} />
        : !review ? <Alert type="info" title={t('workspace.review.empty', { defaultValue: '暂无审阅事实' })} /> : <>
          <Alert type={review.outdated ? 'warning' : review.reviewState === 'NEEDS_ACTION' ? 'error' : 'info'} showIcon
            title={review.outdated
              ? t('workspace.review.outdated', { defaultValue: '证据已更新，原审阅结论已过期，请重新审阅' })
              : review.reviewState === 'ACCEPTED'
                ? t('workspace.review.accepted', { defaultValue: '已人工接受当前证据' })
                : review.reviewState === 'NEEDS_ACTION'
                  ? t('workspace.review.needsAction', { defaultValue: '已标记需要后续处理' })
                  : t('workspace.review.pending', { defaultValue: '尚未人工审阅' })}
            description={t('workspace.review.aiNotice', { defaultValue: 'AI 的“完成/通过”不替代人工结论；任务结果、UNKNOWN 和部分失败均以事实为准。' })} />
          <Descriptions size="small" column={1} style={{ marginTop: 12 }}>
            <Descriptions.Item label={t('workspace.review.run', { defaultValue: '最近运行' })}>
              {review.latestRunId || '-'} · {review.latestRunStatus || 'NONE'}
            </Descriptions.Item>
            <Descriptions.Item label={t('workspace.review.hash', { defaultValue: '证据哈希' })}>
              <Typography.Text code copyable>{review.manifestHash}</Typography.Text>
            </Descriptions.Item>
            <Descriptions.Item label={t('workspace.review.reviewedAt', { defaultValue: '审阅时间' })}>
              {review.reviewedAt ? formatTime(review.reviewedAt) : '-'}
            </Descriptions.Item>
          </Descriptions>
          <div className="review-evidence">
            {review.evidence.map(item => <div className="review-evidence-row" key={`${item.kind}:${item.ref}:${item.state}`}>
              <Tag>{item.kind}</Tag>
              <div className="review-evidence-main">
                <Typography.Text ellipsis={{ tooltip: item.ref }} style={{ maxWidth: '100%' }}>{item.ref}</Typography.Text>
                <Typography.Text type="secondary" style={{ fontSize: 12, overflowWrap: 'anywhere' }}>{item.summary}</Typography.Text>
              </div>
              <Tag color={item.state === 'SUCCESS' || item.state === 'COMPLETED' ? 'green'
                : item.state === 'FAILED' || item.state === 'MISSING' ? 'red'
                  : item.state === 'UNKNOWN' ? 'orange' : 'default'}>{item.state}</Tag>
            </div>)}
          </div>
          <div style={{ marginTop: 16 }}>
            <Input.TextArea rows={3} value={note} onChange={event => setNote(event.target.value)}
              placeholder={t('workspace.review.notePlaceholder', { defaultValue: '可选：记录人工审阅意见' })} />
          </div>
          <Space style={{ marginTop: 12 }}>
            <Button type="primary" loading={busy} disabled={review.outdated} onClick={() => void decide('ACCEPTED')}>
              {t('workspace.review.accept', { defaultValue: '人工接受' })}
            </Button>
            <Button danger loading={busy} disabled={review.outdated} onClick={() => void decide('NEEDS_ACTION')}>
              {t('workspace.review.needsActionButton', { defaultValue: '需要处理' })}
            </Button>
            <Button onClick={() => void refresh()}>{t('common.refresh')}</Button>
          </Space>
        </>}
    </Spin>
  </Drawer>;
}
