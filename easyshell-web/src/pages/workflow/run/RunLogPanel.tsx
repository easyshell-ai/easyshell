import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Empty, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { useReconnectingWebSocket } from '../../../hooks/useReconnectingWebSocket';
import { buildWorkflowRunWsUrl } from '../../../utils/ws';
import { parseAnsi } from './ansi';
import '../workflow.css';

/**
 * Stream live run logs through /ws/workflow/run/{runId} (§6.4). Pass the one-use
 * ticket in the query because browsers cannot set custom WebSocket headers.
 * script-exec logs use /ws/task/log/{taskId} instead.
 *
 * parseAnsi produces styled React elements rather than injecting raw HTML (S6).
 */

const MAX_LINES = 5000;

export interface RunLogPanelProps {
  runId: string;
  /** Stop receiving logs when the parent reports a terminal run. */
  active: boolean;
}

interface LogEntry {
  id: number;
  text: string;
}

const RunLogPanel: React.FC<RunLogPanelProps> = ({ runId, active }) => {
  const { t } = useTranslation();
  const [lines, setLines] = useState<LogEntry[]>([]);
  const containerRef = useRef<HTMLDivElement>(null);
  const seqRef = useRef(0);

  const wsStatus = useReconnectingWebSocket(
    (ticket) => buildWorkflowRunWsUrl(runId, ticket, window.location),
    {
      enabled: active,
      connectKey: runId,
      onMessage: (event) => {
        try {
          const data = JSON.parse(event.data) as { type?: string; nodeKey?: string; message?: string };
          const prefix = data.nodeKey ? `[${data.nodeKey}] ` : '';
          const text = `${prefix}${data.type || 'EVENT'}${data.message ? `: ${data.message}` : ''}`;
          seqRef.current += 1;
          setLines((prev) => [...prev, { id: seqRef.current, text }].slice(-MAX_LINES));
        } catch {
          seqRef.current += 1;
          setLines((prev) => [...prev, { id: seqRef.current, text: String(event.data) }].slice(-MAX_LINES));
        }
      },
    },
  ).status;
  const status = !active ? 'idle' : wsStatus === 'connected' ? 'connected' : wsStatus === 'idle' ? 'idle' : 'disconnected';

  useEffect(() => {
    if (containerRef.current) containerRef.current.scrollTop = containerRef.current.scrollHeight;
  }, [lines]);

  const rendered = useMemo(
    () =>
      lines.map((line) => (
        <div key={line.id} className="wf-log-line">
          {parseAnsi(line.text).map((segment, index) => (
            <span
              key={index}
              style={{
                color: segment.style.color,
                background: segment.style.background,
                fontWeight: segment.style.bold ? 600 : undefined,
                opacity: segment.style.dim ? 0.6 : undefined,
                fontStyle: segment.style.italic ? 'italic' : undefined,
                textDecoration: segment.style.underline ? 'underline' : undefined,
              }}
            >
              {segment.text}
            </span>
          ))}
        </div>
      )),
    [lines]
  );

  return (
    <div>
      <Space size={8} style={{ marginBottom: 8 }}>
        <Tag color={status === 'connected' ? 'green' : status === 'disconnected' ? 'red' : 'default'}>
          {t(`workflow.run.ws.${status}`)}
        </Tag>
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          /ws/workflow/run/{runId}
        </Typography.Text>
      </Space>
      <div
        ref={containerRef}
        className="wf-log-pane"
        role="log"
        aria-live="polite"
        aria-label={t('workflow.run.logLabel')}
        data-testid="run-log"
      >
        {lines.length === 0 ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('workflow.run.noLogs')} /> : rendered}
      </div>
    </div>
  );
};

export default RunLogPanel;
