import { useCallback, useEffect, useMemo, useState } from 'react';
import { Alert, Button, Drawer, Empty, Input, Select, Space, Spin, Tag, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { useWorkspaceModels } from '../../../hooks/useWorkspaceModels';
import {
  fuseMultiRun, getMultiRun, listMultiRuns, startMultiRun, stopMultiRun, type MultiRunGroup,
} from '../../../api/workspaceAutomation';

export default function MultiRunPanel({ open, onClose, workspaceClusterId, onOpenSession }: {
  open: boolean;
  onClose: () => void;
  workspaceClusterId?: number | null;
  onOpenSession: (sessionId: string) => void;
}) {
  const { t } = useTranslation();
  const models = useWorkspaceModels(open);
  const [messageText, setMessageText] = useState('');
  const [selected, setSelected] = useState<string[]>([]);
  const [groups, setGroups] = useState<MultiRunGroup[]>([]);
  const [currentId, setCurrentId] = useState<string | null>(null);
  const [current, setCurrent] = useState<MultiRunGroup | null>(null);
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);

  const options = useMemo(() => models.groups.flatMap(group => group.models.map(model => ({
    value: `${model.provider}|${model.model}`,
    label: model.label || `${model.provider} · ${model.model}`,
  }))), [models.groups]);

  const refreshGroups = useCallback(async () => {
    setLoading(true);
    try {
      const response = await listMultiRuns();
      if (response.code === 200) {
        setGroups(response.data || []);
      }
    } catch {
      message.error(t('workspace.multirun.loadFailed', { defaultValue: '多模型记录加载失败' }));
    } finally { setLoading(false); }
  }, [t]);

  const refreshCurrent = useCallback(async (id: string) => {
    try {
      const response = await getMultiRun(id);
      if (response.code === 200) setCurrent(response.data);
    } catch { /* polling is additive */ }
  }, []);

  useEffect(() => { if (open) void refreshGroups(); }, [open, refreshGroups]);
  useEffect(() => {
    if (!currentId) { setCurrent(null); return; }
    void refreshCurrent(currentId);
  }, [currentId, refreshCurrent]);
  useEffect(() => {
    if (!open || !currentId || !current || !['RUNNING', 'PARTIAL', 'FUSING'].includes(current.state)) return;
    const timer = window.setInterval(() => { void refreshCurrent(currentId); }, 4000);
    return () => window.clearInterval(timer);
  }, [open, currentId, current, refreshCurrent]);

  const start = async () => {
    if (!messageText.trim() || selected.length < 2) return;
    setBusy(true);
    try {
      const lanes = selected.map(value => {
        const [provider, model] = value.split('|');
        return { provider, model };
      });
      const response = await startMultiRun(messageText.trim(), workspaceClusterId ?? null, lanes);
      if (response.code !== 200) throw new Error(response.message);
      setCurrentId(response.data.id);
      setCurrent(response.data);
      setMessageText('');
      setSelected([]);
      await refreshGroups();
    } catch (error) {
      message.error((error as Error).message || t('workspace.multirun.startFailed', { defaultValue: '多模型分析启动失败' }));
    } finally { setBusy(false); }
  };

  const stop = async () => {
    if (!currentId) return;
    setBusy(true);
    try {
      const response = await stopMultiRun(currentId);
      if (response.code === 200) setCurrent(response.data);
    } catch {
      message.error(t('workspace.multirun.stopFailed', { defaultValue: '停止失败' }));
    } finally { setBusy(false); }
  };

  const fuse = async () => {
    if (!currentId) return;
    setBusy(true);
    try {
      const response = await fuseMultiRun(currentId);
      if (response.code !== 200) throw new Error(response.message);
      setCurrent(response.data);
      await refreshGroups();
    } catch (error) {
      message.error((error as Error).message || t('workspace.multirun.fuseFailed', { defaultValue: 'Fusion 失败' }));
    } finally { setBusy(false); }
  };

  const stateTone = (state: string) => state === 'FUSED' || state === 'READY' || state === 'COMPLETED' ? 'green'
    : state === 'FAILED' || state === 'PARTIAL' ? 'orange' : state === 'STOPPED' ? 'default' : 'blue';

  return <Drawer title={t('workspace.multirun.title', { defaultValue: '多模型分析 / Fusion' })} open={open}
    onClose={onClose} width="min(980px, 100vw)" destroyOnClose={false}>
    <Alert type="info" showIcon title={t('workspace.multirun.notice', {
      defaultValue: '多模型 lane 仅运行 PLAN、无工具的分析，不会并行执行主机变更；Fusion 生成合并建议，仍需人工决定。',
    })} />
    <div style={{ marginTop: 12 }}>
      <Input.TextArea rows={3} value={messageText} onChange={event => setMessageText(event.target.value)}
        placeholder={t('workspace.multirun.promptPlaceholder', { defaultValue: '输入要对比分析的问题' })} />
      <Space style={{ marginTop: 8, width: '100%' }} wrap>
        <Select mode="multiple" maxCount={5} value={selected} onChange={values => setSelected(values.slice(0, 5))}
          style={{ minWidth: 360, flex: 1 }} options={options}
          placeholder={t('workspace.multirun.modelsPlaceholder', { defaultValue: '选择 2–5 个模型' })} />
        <Button type="primary" loading={busy} disabled={!messageText.trim() || selected.length < 2}
          onClick={() => void start()}>
          {t('workspace.multirun.start', { defaultValue: '开始对比' })}
        </Button>
      </Space>
    </div>
    <div style={{ marginTop: 16 }}>
      <Space wrap>
        <Select style={{ minWidth: 320 }} value={currentId || undefined} onChange={setCurrentId}
          placeholder={t('workspace.multirun.history', { defaultValue: '最近的多模型分析' })}
          options={groups.map(group => ({ value: group.id, label: `${group.message.slice(0, 40)} · ${group.state}` }))} />
        {current && <Tag color={stateTone(current.state)}>{current.state}</Tag>}
        {current && ['RUNNING', 'PARTIAL'].includes(current.state) &&
          <Button danger loading={busy} onClick={() => void stop()}>{t('workspace.multirun.stop', { defaultValue: '停止全部' })}</Button>}
        {current && ['READY', 'PARTIAL'].includes(current.state) &&
          <Button type="primary" loading={busy} onClick={() => void fuse()}>{t('workspace.multirun.fuse', { defaultValue: 'Fusion 合并' })}</Button>}
        {current?.fusionSessionId &&
          <Button onClick={() => onOpenSession(current.fusionSessionId!)}>{t('workspace.multirun.openFusion', { defaultValue: '打开 Fusion 会话' })}</Button>}
      </Space>
    </div>
    <Spin spinning={loading}>
      {!current ? <Empty style={{ marginTop: 32 }} image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={t('workspace.multirun.empty', { defaultValue: '选择或开始一个多模型分析' })} />
        : <div className="multirun-lanes">
          {current.lanes.map(lane => <div className="multirun-lane" key={lane.id}>
            <div className="multirun-lane-head">
              <strong>{lane.provider || '-'} · {lane.model || '-'}</strong>
              <Tag color={stateTone(lane.state)}>{lane.state}</Tag>
            </div>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>{lane.status}{lane.error ? ` · ${lane.error}` : ''}</Typography.Text>
            <div className="multirun-lane-content">{lane.content || t('workspace.multirun.waiting', { defaultValue: '等待回复…' })}</div>
            {lane.sessionId && <Button size="small" type="link" onClick={() => onOpenSession(lane.sessionId!)}>
              {t('workspace.multirun.openLane', { defaultValue: '打开该 lane 会话' })}
            </Button>}
          </div>)}
        </div>}
    </Spin>
  </Drawer>;
}
