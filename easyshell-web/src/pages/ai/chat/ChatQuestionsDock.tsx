import { useEffect, useState } from 'react';
import { Button, Input, Tag } from 'antd';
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

export default function ChatQuestionsDock({ questions, currentSessionId, answering, onDecide }: {
  questions: ChatQuestion[];
  currentSessionId: string | null;
  answering: string | null;
  onDecide: (questionId: string, decision: ChatQuestionDecision) => Promise<boolean>;
}) {
  if (questions.length === 0) return null;
  return <div className="workspace-questions-dock" aria-label="questions">
    {questions.slice(0, 3).map(question => <QuestionCard key={question.id} question={question}
      currentSessionId={currentSessionId} busy={answering === question.id} onDecide={onDecide} />)}
  </div>;
}
