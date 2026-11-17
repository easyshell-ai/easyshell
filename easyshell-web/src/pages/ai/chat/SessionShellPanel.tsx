import { useCallback, useEffect, useState } from 'react';
import { Alert, Drawer, Empty, Spin, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { getChatTrace } from '../../../api/ai';
import { getSessionEpoch } from '../../../api/request';
import type { ChatTraceEntry } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';

interface ShellRow {
  id: number;
  command: string;
  status: string;
  taskId?: string;
  result?: string;
}

function parseCommand(value?: string): string {
  if (!value) return '';
  try {
    const parsed = JSON.parse(value);
    const command = parsed?.scriptContent ?? parsed?.command ?? parsed?.cmd;
    return typeof command === 'string' ? command : '';
  } catch {
    return '';
  }
}

function parseStatus(value?: string): { status: string; taskId?: string } {
  if (!value) return { status: 'unknown' };
  try {
    const parsed = JSON.parse(value);
    const taskId = typeof parsed?.taskId === 'string' ? parsed.taskId : undefined;
    if (typeof parsed?.status === 'string') return { status: parsed.status, taskId };
    if (typeof parsed?.status === 'number') {
      return { status: parsed.status === 2 ? 'SUCCESS' : [3, 4].includes(parsed.status) ? 'FAILED' : 'RUNNING', taskId };
    }
    return { status: 'RECORDED', taskId };
  } catch {
    return { status: value.length > 80 ? 'RECORDED' : value };
  }
}

/** Mobile-safe shell history; the desktop right rail is not available on phones. */
export default function SessionShellPanel({ open, onClose, sessionId }: {
  open: boolean;
  onClose: () => void;
  sessionId?: string | null;
}) {
  const { t } = useTranslation();
  const [rows, setRows] = useState<ShellRow[]>([]);
  const [loading, setLoading] = useState(false);
  const [failed, setFailed] = useState(false);

  const load = useCallback(async () => {
    if (!sessionId) { setRows([]); return; }
    setLoading(true);
    const epoch = getSessionEpoch();
    try {
      const response = await getChatTrace(sessionId);
      if (epoch !== getSessionEpoch()) return;
      if (response.code !== 200) throw new Error('Trace unavailable');
      const entries: ChatTraceEntry[] = response.data || [];
      const results = new Map<string, string>();
      for (const entry of entries) {
        if (entry.toolResult && entry.iteration != null) {
          results.set(`${entry.iteration}:${entry.toolName}`, entry.toolResult);
        }
      }
      setRows(entries.flatMap(entry => {
        if (entry.role !== 'tool_call' || entry.toolName !== 'executeScript') return [];
        const command = parseCommand(entry.toolArgs);
        if (!command) return [];
        const result = results.get(`${entry.iteration}:${entry.toolName}`);
        const parsed = parseStatus(result);
        return [{ id: entry.id, command, status: parsed.status, taskId: parsed.taskId, result }];
      }).slice(-100).reverse());
      setFailed(false);
    } catch {
      if (epoch === getSessionEpoch()) { setRows([]); setFailed(true); }
    } finally {
      if (epoch === getSessionEpoch()) setLoading(false);
    }
  }, [sessionId]);

  useEffect(() => { if (open) void load(); }, [open, load]);

  return <Drawer title={t('workspace.shellHistory.title', { defaultValue: 'Shell 执行记录' })} open={open}
    onClose={onClose} width="min(560px, 100vw)" destroyOnClose={false}>
    <Spin spinning={loading}>
      {failed && <Alert type="error" showIcon title={t('workspace.shellHistory.failed', { defaultValue: 'Shell 记录加载失败' })} />}
      {!loading && !failed && rows.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={t('workspace.shellHistory.empty', { defaultValue: '当前会话还没有执行过 Shell' })} />}
      <div className="workspace-shell-history-list">
        {rows.map(row => <div className="workspace-shell-history-row" key={row.id}>
          <div className="workspace-shell-history-head">
            <Tag color={row.status === 'SUCCESS' ? 'green' : row.status === 'FAILED' ? 'red' : 'blue'}>{row.status}</Tag>
            {row.taskId && <code>{row.taskId}</code>}
          </div>
          <pre>{maskChatSecrets(row.command)}</pre>
          {row.result && <details>
            <summary>{t('workspace.shellHistory.result', { defaultValue: '查看工具结果' })}</summary>
            <pre>{maskChatSecrets(row.result)}</pre>
          </details>}
        </div>)}
      </div>
    </Spin>
  </Drawer>;
}
