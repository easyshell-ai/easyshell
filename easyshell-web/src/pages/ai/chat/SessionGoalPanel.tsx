import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Drawer, Dropdown, Input, Space, Spin, Tag, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { DownOutlined } from '@ant-design/icons';
import {
  actOnSessionGoal, createSessionGoal, getSessionGoal, type SessionGoal,
} from '../../../api/workspaceAutomation';

export default function SessionGoalPanel({ open, onClose, sessionId, onRunStarted }: {
  open: boolean;
  onClose: () => void;
  sessionId?: string | null;
  onRunStarted?: () => void;
}) {
  const { t } = useTranslation();
  const [goal, setGoal] = useState<SessionGoal | null>(null);
  const [loading, setLoading] = useState(false);
  const [objective, setObjective] = useState('');
  const [busy, setBusy] = useState(false);

  const refresh = useCallback(async () => {
    if (!sessionId) { setGoal(null); return; }
    setLoading(true);
    try {
      const response = await getSessionGoal(sessionId);
      if (response.code === 200) setGoal(response.data || null);
    } catch {
      message.error(t('workspace.goal.loadFailed', { defaultValue: '目标加载失败' }));
    } finally { setLoading(false); }
  }, [sessionId, t]);

  useEffect(() => { if (open) void refresh(); }, [open, refresh]);

  const create = async () => {
    if (!sessionId || !objective.trim()) return;
    setBusy(true);
    try {
      const response = await createSessionGoal(sessionId, objective.trim(), false);
      if (response.code !== 200) throw new Error(response.message);
      setObjective('');
      await refresh();
    } catch (error) {
      message.error((error as Error).message || t('workspace.goal.saveFailed', { defaultValue: '目标保存失败' }));
    } finally { setBusy(false); }
  };

  const act = async (action: 'PAUSE' | 'RESUME' | 'COMPLETE' | 'BLOCK' | 'CONTINUE' | 'CONFIG',
                       extra?: { autoContinue?: boolean }) => {
    if (!sessionId || !goal) return;
    setBusy(true);
    try {
      const response = await actOnSessionGoal(sessionId, {
        action, expectedVersion: goal.version, autoContinue: extra?.autoContinue,
      });
      if (response.code !== 200) throw new Error(response.message);
      setGoal(response.data);
      if (action === 'CONTINUE') onRunStarted?.();
    } catch (error) {
      message.error((error as Error).message || t('workspace.goal.saveFailed', { defaultValue: '目标更新失败' }));
    } finally { setBusy(false); }
  };

  const stateTone = goal?.state === 'ACTIVE' ? 'green' : goal?.state === 'BLOCKED' ? 'red'
    : goal?.state === 'COMPLETED' ? 'blue' : 'default';

  return <Drawer title={t('workspace.goal.title', { defaultValue: '会话目标' })} open={open} onClose={onClose}
    width="min(520px, 100vw)" destroyOnClose={false}>
    <Spin spinning={loading}>
      {!sessionId ? <Alert type="info" title={t('workspace.goal.noSession', { defaultValue: '请先打开或创建会话' })} /> : !goal ? <>
        <Typography.Paragraph type="secondary">
          {t('workspace.goal.hint', { defaultValue: '适用场景：需要 AI 分多轮持续推进同一个分析目标时。普通问答不需要创建。目标只做只读分析，不会执行主机变更，也不会扩大范围。' })}
        </Typography.Paragraph>
        <Input.TextArea rows={4} value={objective} onChange={event => setObjective(event.target.value)}
          placeholder={t('workspace.goal.objectivePlaceholder', { defaultValue: '例如：完成本次容量风险分析并给出验证清单' })} />
        <div style={{ marginTop: 16 }}>
          <Button type="primary" loading={busy} disabled={!objective.trim()} onClick={() => void create()}>
            {t('workspace.goal.create', { defaultValue: '创建目标' })}
          </Button>
        </div>
      </> : <>
        <Typography.Paragraph type="secondary" className="goal-intro">
          {t('workspace.goal.when', { defaultValue: '适用场景：需要 AI 分多轮持续推进同一个分析目标时；普通问答不需要创建目标。' })}
        </Typography.Paragraph>
        <Space wrap style={{ marginBottom: 12 }}>
          <Tag color={stateTone}>{goal.state}</Tag>
          {goal.latestRunStatus && <Tag>{goal.latestRunStatus}</Tag>}
          {goal.autoContinue && <Tag color="blue">{t('workspace.goal.autoOn', { defaultValue: '自动继续' })}</Tag>}
        </Space>
        <Typography.Paragraph style={{ whiteSpace: 'pre-wrap' }}>{goal.objective}</Typography.Paragraph>
        {goal.reason && <Alert type={goal.state === 'BLOCKED' ? 'error' : 'info'} showIcon title={goal.reason} />}
        <Space wrap style={{ marginTop: 12 }}>
          {goal.state !== 'COMPLETED' && <Button type="primary" loading={busy}
            disabled={goal.latestRunStatus === 'RUNNING' || goal.latestRunStatus === 'STOPPING'}
            onClick={() => void act('CONTINUE')}>
            {t('workspace.goal.continue', { defaultValue: '继续推进' })}
          </Button>}
          <Dropdown trigger={['click']} menu={{ items: [
            ...(goal.state === 'ACTIVE'
              ? [{ key: 'pause', label: t('workspace.goal.pause', { defaultValue: '暂停' }), onClick: () => void act('PAUSE') }]
              : goal.state !== 'COMPLETED'
                ? [{ key: 'resume', label: t('workspace.goal.resume', { defaultValue: '恢复' }), onClick: () => void act('RESUME') }]
                : []),
            ...(goal.state !== 'COMPLETED' ? [
              { key: 'complete', label: t('workspace.goal.complete', { defaultValue: '标记完成' }), onClick: () => void act('COMPLETE') },
              { key: 'block', label: t('workspace.goal.block', { defaultValue: '标记受阻' }), onClick: () => void act('BLOCK') },
              { key: 'auto', label: t('workspace.goal.autoContinue', { defaultValue: '自动继续（仅 PLAN、无工具）' }) + (goal.autoContinue ? '：开' : '：关'), onClick: () => void act('CONFIG', { autoContinue: !goal.autoContinue }) },
            ] : []),
          ] }}>
            <Button loading={busy}>{t('workspace.goal.more', { defaultValue: '更多' })} <DownOutlined /></Button>
          </Dropdown>
        </Space>
      </>}
    </Spin>
  </Drawer>;
}
