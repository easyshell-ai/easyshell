import { useEffect, useState } from 'react';
import { Alert, Button, Input, Tag } from 'antd';
import { CheckCircleOutlined, ClockCircleOutlined, CloseCircleOutlined, QuestionCircleOutlined, StopOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { Root, PhrasingContent } from 'mdast';
import remarkGfm from 'remark-gfm';
import { visit } from 'unist-util-visit';
import type { ChatQuestion, ChatQuestionDecision } from '../../../api/questions';
import MarkdownContent from '../../../components/MarkdownContent';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import SkillApproval from './SkillApproval';
import './ChatQuestionsDock.css';

export interface PendingQuestionProps {
  question: ChatQuestion;
  currentSessionId: string | null;
  busy: boolean;
  onDecide: (questionId: string, decision: ChatQuestionDecision) => Promise<boolean>;
}

export function PendingQuestionCard(props: PendingQuestionProps) {
  const { currentSessionId, question } = props;
  const key = JSON.stringify([currentSessionId, question.sessionId, question.id, question.version]);
  if (question.requestType === 'SKILL_APPROVAL') {
    const skill = question.skillExecution;
    const review = JSON.stringify([key, skill?.skillId, skill?.revision, skill?.path, skill?.digest]);
    return <SkillApproval key={review} {...props} />;
  }
  return <QuestionForm key={key} {...props} />;
}

function questionLineBreaks() {
  return (tree: Root) => {
    visit(tree, 'text', (node, index, parent) => {
      if (!parent || index == null || !/[\r\n]/.test(node.value)) return;
      const parts: PhrasingContent[] = [];
      for (const [i, value] of node.value.split(/\r\n?|\n/).entries()) {
        if (i) parts.push({ type: 'break' });
        if (value) parts.push({ type: 'text', value });
      }
      parent.children.splice(index, 1, ...parts);
      return index + parts.length;
    });
  };
}

const questionPlugins = [remarkGfm, questionLineBreaks];

function QuestionPrompt({ question }: { question: ChatQuestion }) {
  return <MarkdownContent content={maskChatSecrets(question.question)} remarkPlugins={questionPlugins} hideImages />;
}

function useAnswerVisibility(field: HTMLTextAreaElement | null) {
  useEffect(() => {
    const viewport = field?.closest<HTMLElement>('.ai-chat-messages');
    if (!field || !viewport) return;
    const visual = window.visualViewport;
    let frame: number;
    const reveal = () => {
      if (document.activeElement !== field) return;
      const bounds = viewport.getBoundingClientRect();
      const top = Math.max(bounds.top, visual?.offsetTop ?? 0);
      const bottom = Math.min(bounds.bottom, visual ? visual.offsetTop + visual.height : window.innerHeight);
      const rect = field.getBoundingClientRect();
      if (bottom <= top || (rect.top >= top && rect.bottom <= bottom)) return;
      const cardBottom = field.closest('.workspace-question-card')?.getBoundingClientRect().bottom ?? rect.bottom;
      const inset = Math.max(4, (bottom - top - (cardBottom - rect.top)) / 2);
      viewport.scrollTop += rect.top - top - inset;
    };
    const schedule = () => {
      cancelAnimationFrame(frame);
      // Apply the correction after the transcript's resize-driven tail follow.
      frame = requestAnimationFrame(() => { frame = requestAnimationFrame(reveal); });
    };
    const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(schedule);
    observer?.observe(viewport);
    observer?.observe(field);
    visual?.addEventListener('resize', schedule);
    visual?.addEventListener('scroll', schedule);
    window.addEventListener('resize', schedule);
    schedule();
    return () => {
      cancelAnimationFrame(frame);
      observer?.disconnect();
      visual?.removeEventListener('resize', schedule);
      visual?.removeEventListener('scroll', schedule);
      window.removeEventListener('resize', schedule);
    };
  }, [field]);
}

function QuestionForm({ question, currentSessionId, busy, onDecide }: PendingQuestionProps) {
  const { t } = useTranslation();
  const [selected, setSelected] = useState<string[]>([]);
  const [text, setText] = useState('');
  const [focused, setFocused] = useState<HTMLTextAreaElement | null>(null);
  useAnswerVisibility(focused);
  const hasOptions = question.options.length > 0;
  const allowText = question.allowText ?? (question.requestType == null || question.requestType === 'ASK');
  const answerText = allowText ? text.trim() : '';
  const toggle = (option: string) => {
    if (question.multiple) {
      setSelected(previous => previous.includes(option) ? previous.filter(item => item !== option) : [...previous, option]);
    } else {
      setSelected(previous => allowText && previous.includes(option) ? [] : [option]);
    }
  };
  const canSubmit = selected.length > 0 || answerText.length > 0;
  const isMcpApproval = question.requestType === 'MCP_APPROVAL';
  const decide = (action: 'ANSWER' | 'SKIP' | 'REJECT') => {
    void onDecide(question.id, {
      action, values: action === 'ANSWER' ? selected : undefined,
      text: action === 'ANSWER' && answerText ? answerText : undefined,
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
      {hasOptions && <Tag>{question.multiple ? t('questions.multiple') : t('questions.single')}</Tag>}
    </div>
    <div className="workspace-question-text"><QuestionPrompt question={question} /></div>
    {hasOptions && <div className="workspace-question-options">
      {question.options.map(option => <button key={option} type="button" disabled={busy}
        className={`workspace-question-option${selected.includes(option) ? ' is-selected' : ''}`}
        aria-pressed={selected.includes(option)} onClick={() => toggle(option)}>{maskChatSecrets(option)}</button>)}
    </div>}
    {allowText && <Input.TextArea className="workspace-question-answer" value={text} disabled={busy} maxLength={4000}
      onFocus={event => setFocused(event.currentTarget)} onBlur={() => setFocused(null)}
      onChange={event => setText(event.target.value)} autoSize={{ minRows: 2, maxRows: 6 }}
      placeholder={t(selected.length ? 'questions.textPlaceholder' : 'questions.answerPlaceholder')} aria-label={t('questions.text')} />}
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
  const answered = question.state === 'ANSWERED';
  const skill = question.requestType === 'SKILL_APPROVAL';
  const answer = answered
    ? skill ? t('questions.skillApproved')
      : [...(question.answerValues || []).map(value => maskChatSecrets(value)), maskChatSecrets(question.answerText || '')].filter(Boolean).join(' · ')
    : question.state === 'SKIPPED' ? t('questions.skipped')
      : question.state === 'REJECTED' ? t('questions.rejected')
        : question.state === 'EXPIRED' ? t('questions.expired')
          : t('questions.cancelled');
  const icon = answered ? <CheckCircleOutlined /> : question.state === 'SKIPPED' || question.state === 'CANCELLED'
    ? <StopOutlined /> : question.state === 'EXPIRED' ? <ClockCircleOutlined /> : <CloseCircleOutlined />;
  return <div className="workspace-question-history-card">
    <div className="workspace-question-history-q">
      <QuestionCircleOutlined />
      {skill || question.requestType === 'MCP_APPROVAL'
        ? <span>{skill && `${t('questions.skillSandbox')} · `}{maskChatSecrets(question.question)}</span>
        : <QuestionPrompt question={question} />}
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
export function ChatQuestionTimelineCard({ question, currentSessionId, busy, onDecide, onMounted }: PendingQuestionProps & {
  onMounted?: (question: ChatQuestion) => (() => void) | undefined;
}) {
  useEffect(() => {
    if (!busy && question.sessionId === currentSessionId) return onMounted?.(question);
  }, [busy, currentSessionId, onMounted, question]);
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
