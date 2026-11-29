import { useState } from 'react';
import { Alert, Spin } from 'antd';
import { DownOutlined, RightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import type { AiChatCompaction } from './types';

interface ContextCompactionNoticeProps {
  compaction: AiChatCompaction;
}

function tokenText(value: number | null | undefined, locale?: string): string {
  return value == null ? '—' : value.toLocaleString(locale);
}

function summaryPreview(summary: string): string {
  const oneLine = summary.replace(/\s+/g, ' ').trim();
  return oneLine.length > 180 ? `${oneLine.slice(0, 177)}…` : oneLine;
}

/** Model-context checkpoint notice; transcript rows are never removed or hidden. */
export default function ContextCompactionNotice({
  compaction,
}: ContextCompactionNoticeProps) {
  const { t, i18n } = useTranslation();
  const [expanded, setExpanded] = useState(false);

  if (compaction.status === 'RUNNING') {
    return (
      <div className="workspace-compaction-notice" data-status="running" role="status">
        <Spin size="small" />
        <span>{t('workspace.compaction.running')}</span>
      </div>
    );
  }

  if (compaction.status === 'FAILED') {
    const reason = compaction.error ? maskChatSecrets(compaction.error) : undefined;
    return (
      <Alert
        className="workspace-compaction-notice"
        data-status="failed"
        type="warning"
        showIcon
        title={t('workspace.compaction.failed')}
        description={reason}
      />
    );
  }

  const summary = compaction.summary?.trim();
  const reasonKey = compaction.reason === 'AUTO'
    ? 'workspace.compaction.auto'
    : compaction.reason === 'MANUAL'
      ? 'workspace.compaction.manual'
      : compaction.reason === 'OVERFLOW'
        ? 'workspace.compaction.overflow'
        : null;
  const tokens = t('workspace.compaction.tokens', {
    before: tokenText(compaction.tokensBefore, i18n.language),
    after: tokenText(compaction.tokensAfter, i18n.language),
  });
  return (
    <section className="workspace-compaction-notice" data-status="completed">
      <button
        type="button"
        className="workspace-compaction-head"
        aria-expanded={expanded}
        aria-label={t(expanded ? 'workspace.compaction.hideSummary' : 'workspace.compaction.showSummary')}
        onClick={() => setExpanded(value => !value)}
      >
        {expanded ? <DownOutlined aria-hidden="true" /> : <RightOutlined aria-hidden="true" />}
        <span className="workspace-compaction-title">{t('workspace.compaction.completedTitle')}</span>
        <span className="workspace-compaction-meta">
          {reasonKey && <span>{t(reasonKey)}</span>}
          <span>{tokens}</span>
        </span>
      </button>
      {summary && (expanded
        ? <pre className="workspace-compaction-summary" data-expanded="true">{maskChatSecrets(summary)}</pre>
        : <p className="workspace-compaction-preview">{maskChatSecrets(summaryPreview(summary))}</p>)}
    </section>
  );
}
