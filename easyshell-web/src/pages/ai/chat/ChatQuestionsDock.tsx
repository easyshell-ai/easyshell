import { useEffect, useState } from 'react';
import { Alert, Button, Input, Tag } from 'antd';
import { CheckCircleOutlined, ClockCircleOutlined, CloseCircleOutlined, QuestionCircleOutlined, StopOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { ChatQuestion, ChatQuestionDecision } from '../../../api/questions';
import { maskChatSecrets } from '../../../utils/chatDisplay';

function QuestionCard({ question, currentSessionId, busy, onDecide }: {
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
  const decide = (action: 'ANSWER' | 'SKIP' | 'REJECT') => {
    void onDecide(question.id, {
      action, values: action === 'ANSWER' ? selected : undefined,
      text: action === 'ANSWER' && text.trim() ? text.trim() : undefined,
      expectedVersion: question.version,
    });
  };
  return <div className="workspace-question-card">
    <div className="workspace-question-head">
      <span>{question.sessionId === currentSessionId
        ? t('questions.title', { defaultValue: '需要你的回答' })
        : t('questions.fromChild', { defaultValue: '子 Agent 需要你的回答' })}</span>
      <Tag>{question.multiple ? t('questions.multiple', { defaultValue: '多选' }) : t('questions.single', { defaultValue: '单选' })}</Tag>
    </div>
    <div className="workspace-question-text">{maskChatSecrets(question.question)}</div>
    {question.options.length > 0 && <div className="workspace-question-options">
      {question.options.map(option => <button key={option} type="button"
        className={`workspace-question-option${selected.includes(option) ? ' is-selected' : ''}`}
        aria-pressed={selected.includes(option)} onClick={() => toggle(option)}>{maskChatSecrets(option)}</button>)}
    </div>}
    {question.allowText && <Input.TextArea value={text} onChange={event => setText(event.target.value)} autoSize={{ minRows: 1, maxRows: 4 }}
      placeholder={t('questions.textPlaceholder', { defaultValue: '补充说明（可选）' })} aria-label={t('questions.text', { defaultValue: '回答文本' })} />}
    <div className="workspace-question-actions">
      <Button type="primary" size="small" loading={busy} disabled={!canSubmit}
        onClick={() => decide('ANSWER')}>{t('questions.submit', { defaultValue: '提交回答' })}</Button>
      {question.allowSkip && <Button size="small" loading={busy}
        onClick={() => decide('SKIP')}>{t('questions.skip', { defaultValue: '跳过' })}</Button>}
      <Button size="small" danger loading={busy}
        onClick={() => decide('REJECT')}>{t('questions.reject', { defaultValue: '拒绝' })}</Button>
    </div>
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
  return <div className="workspace-questions-dock" aria-label="questions">
    {runEnded && <Alert type="warning" showIcon title={t('questions.runEnded')} />}
    {questions.length > 0 && <div className="workspace-questions-hint">
      {t('questions.newMessageDiscards', { defaultValue: '发送新消息将放弃当前提问' })}
    </div>}
    {questions.slice(0, 3).map(question => <QuestionCard key={question.id} question={question}
      currentSessionId={currentSessionId} busy={answering === question.id} onDecide={onDecide} />)}
  </div>;
}


export function ChatQuestionsHistory({ questions, currentSessionId }: {
  questions: ChatQuestion[];
  currentSessionId: string | null;
}) {
  const { t } = useTranslation();
  if (!questions.length) return null;
  return <div className="workspace-question-history" aria-label={t('questions.history', { defaultValue: '问答记录' })}>
    {questions.slice(-20).map(question => {
      const answered = question.state === 'ANSWERED';
      const answer = answered
        ? [...(question.answerValues || []), question.answerText || ''].filter(Boolean).join(' · ')
        : question.state === 'SKIPPED' ? t('questions.skipped', { defaultValue: '已跳过' })
          : question.state === 'REJECTED' ? t('questions.rejected', { defaultValue: '已拒绝' })
            : question.state === 'EXPIRED' ? t('questions.expired', { defaultValue: '已过期' })
              : t('questions.cancelled', { defaultValue: '已取消' });
      const icon = answered ? <CheckCircleOutlined /> : question.state === 'SKIPPED' || question.state === 'CANCELLED'
        ? <StopOutlined /> : question.state === 'EXPIRED' ? <ClockCircleOutlined /> : <CloseCircleOutlined />;
      return <div className="workspace-question-history-card" key={question.id}>
        <div className="workspace-question-history-q">
          <QuestionCircleOutlined />
          <span>{maskChatSecrets(question.question)}</span>
          {question.sessionId !== currentSessionId && <Tag>{t('questions.fromChild', { defaultValue: '子 Agent 提问' })}</Tag>}
        </div>
        <div className="workspace-question-history-a">
          {icon}
          <span>{maskChatSecrets(answer || '—')}</span>
          <Tag color={answered ? 'green' : question.state === 'EXPIRED' ? 'orange' : 'default'}>
            {question.state === 'ANSWERED' ? t('questions.answered', { defaultValue: '已回答' })
              : question.state === 'SKIPPED' ? t('questions.skippedShort', { defaultValue: '跳过' })
                : question.state === 'REJECTED' ? t('questions.rejectedShort', { defaultValue: '拒绝' })
                  : question.state === 'EXPIRED' ? t('questions.expiredShort', { defaultValue: '过期' })
                    : t('questions.cancelledShort', { defaultValue: '取消' })}
          </Tag>
        </div>
      </div>;
    })}
  </div>;
}
