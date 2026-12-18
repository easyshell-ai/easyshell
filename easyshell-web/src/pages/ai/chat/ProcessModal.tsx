import React from 'react';
import { Modal, Empty, theme } from 'antd';
import {
  EyeOutlined,
  ApartmentOutlined,
  SyncOutlined,
  InfoCircleOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { ExecutionPlanView, ReviewHistoryEntry, ToolCallView } from './components';
import { reviewPhase } from './thinkingMarkers';
import type { ProcessData } from './types';
import type { AiChatSegment, AiToolCall } from '../../../types';
import { matchingToolOutcome } from './toolOutcome';
import { isShellTool } from './shellInvocations';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';
import { uniqueWorkflowDraftResults } from './workflowToolResult';
import RequestDetails from './RequestDetails';

interface ProcessModalProps {
  visible: boolean;
  onClose: () => void;
  processData: ProcessData | null;
  assistantSegments?: AiChatSegment[];
  requestTarget?: { sessionId: string; messageId: number };
}

const ProcessModal: React.FC<ProcessModalProps> = ({ visible, onClose, processData, assistantSegments, requestTarget }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  // Use whole sealed rows, never attach a receipt to client-supplied parameters or results.
  // Shell and approval evidence is resolved in the transcript, not in this legacy trace.
  const sealedCalls = assistantSegments?.flatMap<AiToolCall>(segment => {
    if (segment.kind !== 'tool' || !segment.toolName) return [];
    const { toolCallId, toolName, toolArgs, toolResult } = segment;
    const toolOutcome = segment.approvalTaskId || isShellTool(toolName) ? undefined
      : matchingToolOutcome(segment.toolOutcome, toolCallId, toolName);
    return [{ toolCallId, toolName, toolArgs: toolArgs || '', toolResult, toolOutcome }];
  });
  const trustedCalls = sealedCalls?.some(call => call.toolOutcome) ? sealedCalls : undefined;
  const trace = trustedCalls ? { plan: null, thinkingLog: [], ...processData, toolCalls: trustedCalls } : processData;
  
  return (
  <Modal
    title={
      <span style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <EyeOutlined style={{ color: token.colorPrimary }} />
        {t('process.title')}
      </span>
    }
    open={visible}
    onCancel={onClose}
    footer={null}
    width={720}
    styles={{ body: { maxHeight: '70vh', overflowY: 'auto' } }}
  >
    {visible && requestTarget && <RequestDetails {...requestTarget} />}
    {!requestTarget && !trace && <Empty description={t('process.noData')} image={Empty.PRESENTED_IMAGE_SIMPLE} />}
    {trace && (() => {
      const data = trace;
      return (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          {uniqueWorkflowDraftResults(data.toolResults).map(result => <WorkflowDraftResultCard key={result.callId} trustedWorkflowDraftResult={result} />)}
          {data.plan && (
            <div>
              <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8, color: token.colorPrimary }}>
                <ApartmentOutlined style={{ marginRight: 6 }} />
                {t('process.executionPlan')}
              </div>
              <ExecutionPlanView plan={data.plan} currentStepIndex={-1} />
            </div>
          )}
          {data.thinkingLog.length > 0 && (
            <div>
              <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8, color: token.colorPrimary }}>
                <SyncOutlined style={{ marginRight: 6 }} />
                {t('process.thinkingProcess', { count: data.thinkingLog.length })}
              </div>
              <div style={{
                maxHeight: 240,
                overflowY: 'auto',
                padding: '8px 10px',
                background: token.colorFillTertiary,
                borderRadius: 6,
                borderLeft: `3px solid ${token.colorPrimary}`,
              }}>
                {data.thinkingLog.map((msg, i) => {
                  const phase = reviewPhase(msg);
                  if (phase) return <ReviewHistoryEntry key={i} phase={phase} message={msg} />;
                  return <div key={i} style={{ display: 'flex', alignItems: 'flex-start', gap: 8, padding: '3px 0', fontSize: 13 }}>
                    <InfoCircleOutlined style={{ color: token.colorTextTertiary, fontSize: 12, flexShrink: 0, marginTop: 3 }} />
                    <span style={{ color: token.colorTextSecondary }}>{maskChatSecrets(msg)}</span>
                  </div>;
                })}
              </div>
            </div>
          )}
          {data.toolCalls.length > 0 && (
            <div>
              <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8, color: token.colorWarning }}>
                <ThunderboltOutlined style={{ marginRight: 6 }} />
                {t('process.toolCalls', { count: data.toolCalls.length })}
              </div>
              {data.toolCalls.map((tc, i) => (
                <ToolCallView key={i} toolName={tc.toolName} toolArgs={tc.toolArgs} toolResult={tc.toolResult}
                  toolCallId={tc.toolCallId} toolOutcome={trustedCalls?.[i].toolOutcome} />
              ))}
            </div>
          )}
          {!requestTarget && !data.plan && data.thinkingLog.length === 0 && data.toolCalls.length === 0 && !uniqueWorkflowDraftResults(data.toolResults).length && (
            <Empty description={t('process.noData')} image={Empty.PRESENTED_IMAGE_SIMPLE} />
          )}
        </div>
      );
    })()}
  </Modal>
);
};

export default ProcessModal;
