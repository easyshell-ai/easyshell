import { useEffect, useState } from 'react';
import { Alert, Button, Input, Tag } from 'antd';
import { CheckCircleOutlined, ClockCircleOutlined, CloseCircleOutlined, QuestionCircleOutlined, StopOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { ChatQuestion, ChatQuestionDecision } from '../../../api/questions';
import { maskChatSecrets } from '../../../utils/chatDisplay';

// The stored option values are submitted verbatim, including in older sessions.
function questionCopy(question: ChatQuestion, t: ReturnType<typeof useTranslation>['t']) {
  const current = /^The AI has called `([^`]+)` (\d+) times with the same arguments\. It may be stuck in a loop\. Continue or stop\?$/.exec(question.question);
  const legacy = /^AI 已经第 (\d+) 次用同样的参数调用 `([^`]+)`，可能陷入了循环。继续还是停止？$/.exec(question.question);
  const tool = current?.[1] ?? legacy?.[2];
  const calls = current?.[2] ?? legacy?.[1];
  const [proceed, stop] = question.options;
  const systemQuestion = question.options.length === 2 && (current
    ? proceed === 'Continue' && stop === 'Stop'
    : !!legacy && /^继续$/.test(proceed) && /^停止$/.test(stop));
  return {
    text: systemQuestion && tool && calls
      ? t('questions.repeatedTool', { tool: maskChatSecrets(tool), calls })
      : maskChatSecrets(question.question),
    option: (value: string) => systemQuestion && value === proceed ? t('questions.continueTool')
      : systemQuestion && value === stop ? t('questions.stopTool') : maskChatSecrets(value),
  };
}

export function PendingQuestionCard({ question, currentSessionId, busy, onDecide }: {
  question: ChatQuestion;
  currentSessionId: string | null;
  busy: boolean;
  onDecide: (questionId: string, decision: ChatQuestionDecision) => Promise<boolean>;
}) {
  const { t } = useTranslation();
  const [selected, setSelected] = useState<string[]>([]);
  const [text, setText] = useState('');
  useEffect(() => { setSelected([]); setText(''); }, [question.id]);
  const toggle = (option: string) => {
    if (question.multiple) {
      setSelected(previous => previous.includes(option) ? previous.filter(item => item !== option) : [...previous, option]);
    } else {
      setSelected([option]);
    }
  };
  const canSubmit = selected.length > 0 || text.trim().length > 0;
  const isMcpApproval = question.requestType === 'MCP_APPROVAL';
  const copy = questionCopy(question, t);
  const decide = (action: 'ANSWER' | 'SKIP' | 'REJECT') => {
    void onDecide(question.id, {
      action, values: action === 'ANSWER' ? selected : undefined,
      text: action === 'ANSWER' && text.trim() ? text.trim() : undefined,
      expectedVersion: question.version,
    });
  };
  if (isMcpApproval) {
    const approval = question.options.length === 1 ? question.options[0] : undefined;
    return <div className="workspace-question-card">
      <div className="workspace-question-head"><span>MCP</span></div>
      <div className="workspace-question-text" style={{ whiteSpace: 'pre-line' }}>{maskChatSecrets(question.question)}</div>
      <div className="workspace-question-actions">
        <Button type="primary" size="small" loading={busy} disabled={!approval} onClick={() => {
          if (approval) void onDecide(question.id, { action: 'ANSWER', values: [approval], expectedVersion: question.version });
        }}>{t('approval.approve')}</Button>
        <Button size="small" danger loading={busy} onClick={() => decide('REJECT')}>{t('questions.reject')}</Button>
      </div>
    </div>;
  }
  return <div className="workspace-question-card">
    <div className="workspace-question-head">
      <span>{question.sessionId === currentSessionId
        ? t('questions.title')
        : t('questions.fromChild')}</span>
      <Tag>{question.multiple ? t('questions.multiple') : t('questions.single')}</Tag>
    </div>
    <div className="workspace-question-text">{copy.text}</div>
    {question.options.length > 0 && <div className="workspace-question-options">
      {question.options.map(option => <button key={option} type="button"
        className={`workspace-question-option${selected.includes(option) ? ' is-selected' : ''}`}
        aria-pressed={selected.includes(option)} onClick={() => toggle(option)}>{copy.option(option)}</button>)}
    </div>}
    {question.allowText && <Input.TextArea value={text} onChange={event => setText(event.target.value)} autoSize={{ minRows: 1, maxRows: 4 }}
      placeholder={t('questions.textPlaceholder')} aria-label={t('questions.text')} />}
    <div className="workspace-question-actions">
      <Button type="primary" size="small" loading={busy} disabled={!canSubmit}
        onClick={() => decide('ANSWER')}>{t('questions.submit')}</Button>
      {question.allowSkip && <Button size="small" loading={busy}
        onClick={() => decide('SKIP')}>{t('questions.skip')}</Button>}
      <Button size="small" danger loading={busy}
        onClick={() => decide('REJECT')}>{t('questions.reject')}</Button>
    </div>
  </div>;
}

export function QuestionHistoryCard({ question, currentSessionId }: {
  question: ChatQuestion;
  currentSessionId: string | null;
}) {
  const { t } = useTranslation();
  const copy = questionCopy(question, t);
  const answered = question.state === 'ANSWERED';
  const answer = answered
    ? [...(question.answerValues || []).map(copy.option), maskChatSecrets(question.answerText || '')].filter(Boolean).join(' · ')
    : question.state === 'SKIPPED' ? t('questions.skipped')
      : question.state === 'REJECTED' ? t('questions.rejected')
        : question.state === 'EXPIRED' ? t('questions.expired')
          : t('questions.cancelled');
  const icon = answered ? <CheckCircleOutlined /> : question.state === 'SKIPPED' || question.state === 'CANCELLED'
    ? <StopOutlined /> : question.state === 'EXPIRED' ? <ClockCircleOutlined /> : <CloseCircleOutlined />;
  return <div className="workspace-question-history-card">
    <div className="workspace-question-history-q">
      <QuestionCircleOutlined />
      <span>{copy.text}</span>
      {question.sessionId !== currentSessionId && <Tag>{t('questions.fromChild')}</Tag>}
    </div>
    <div className="workspace-question-history-a">
      {icon}
      <span>{answer || '—'}</span>
      <Tag color={answered ? 'green' : question.state === 'EXPIRED' ? 'orange' : 'default'}>
        {question.state === 'ANSWERED' ? t('questions.answered')
          : question.state === 'SKIPPED' ? t('questions.skippedShort')
            : question.state === 'REJECTED' ? t('questions.rejectedShort')
              : question.state === 'EXPIRED' ? t('questions.expiredShort')
                : t('questions.cancelledShort')}
      </Tag>
    </div>
  </div>;
}

/** One timeline slot: interactive while pending, compact history after a decision. */
export function ChatQuestionTimelineCard({ question, currentSessionId, busy, onDecide }: {
  question: ChatQuestion;
  currentSessionId: string | null;
  busy: boolean;
  onDecide: (questionId: string, decision: ChatQuestionDecision) => Promise<boolean>;
}) {
  return <div className="workspace-timeline-card" data-question-id={question.id}>
    {question.state === 'PENDING'
      ? <PendingQuestionCard question={question} currentSessionId={currentSessionId}
        busy={busy} onDecide={onDecide} />
      : <QuestionHistoryCard question={question} currentSessionId={currentSessionId} />}
  </div>;
}

export default function ChatQuestionsDock({ questions, currentSessionId, answering, runEnded, onDecide }: {
  questions: ChatQuestion[];
  currentSessionId: string | null;
  answering: string | null;
  runEnded?: boolean;
  onDecide: (questionId: string, decision: ChatQuestionDecision) => Promise<boolean>;
}) {
  const { t } = useTranslation();
  if (questions.length === 0 && !runEnded) return null;
  return <div className="workspace-questions-dock" aria-label={t('questions.title')}>
    {runEnded && <Alert type="warning" showIcon title={t('questions.runEnded')} />}
    {questions.length > 0 && <div className="workspace-questions-hint">
      {t('questions.newMessageDiscards')}
    </div>}
    {questions.slice(0, 3).map(question => <PendingQuestionCard key={question.id} question={question}
      currentSessionId={currentSessionId} busy={answering === question.id} onDecide={onDecide} />)}
  </div>;
}


export function ChatQuestionsHistory({ questions, currentSessionId }: {
  questions: ChatQuestion[];
  currentSessionId: string | null;
}) {
  const { t } = useTranslation();
  if (!questions.length) return null;
  return <div className="workspace-question-history" aria-label={t('questions.history')}>
    {questions.slice(-20).map(question => <QuestionHistoryCard key={question.id}
      question={question} currentSessionId={currentSessionId} />)}
  </div>;
}
