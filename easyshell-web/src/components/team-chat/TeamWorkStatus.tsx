import { useTranslation } from 'react-i18next';
import type { TeamWork } from '../../types/aiTeam';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { TeamBudgetNotice } from './TeamConversationHeader';
import './team-chat.css';

export interface TeamWorkStatusProps {
  works: readonly TeamWork[];
  onInspectWork?: (workItemId: string) => void;
  /** A request, never a claim that the model/provider has stopped. */
  onRequestCancel?: (workItemId: string) => void;
}

export function TeamWorkStatus({ works, onInspectWork, onRequestCancel }: TeamWorkStatusProps) {
  const { t } = useTranslation();
  const states = {
    QUEUED: t('teamChat.work.queued', { defaultValue: '排队中' }),
    RUNNING: t('teamChat.work.running', { defaultValue: '运行中' }),
    WAITING_USER: t('teamChat.work.waiting', { defaultValue: '等待用户' }),
    PAUSED: t('teamChat.work.paused', { defaultValue: '已暂停' }),
    CANCELLING: t('teamChat.work.cancelling', { defaultValue: '已请求取消，等待确认' }),
    FINISHED: t('teamChat.work.finished', { defaultValue: '已结束' }),
  };
  const outcomes = {
    COMPLETED: t('teamChat.outcome.completed', { defaultValue: '已完成' }),
    PARTIAL: t('teamChat.outcome.partial', { defaultValue: '部分完成' }),
    FAILED: t('teamChat.outcome.failed', { defaultValue: '失败' }),
    CANCELLED: t('teamChat.outcome.cancelled', { defaultValue: '已取消' }),
    UNKNOWN: t('teamChat.outcome.unknown', { defaultValue: '结果未知，需查证' }),
  };
  if (!works.length) return null;
  return <section className="team-chat-work" aria-label={t('teamChat.work.title', { defaultValue: '工作状态' })}>
    <h3>{t('teamChat.work.title', { defaultValue: '工作状态' })}</h3>
    <ul>{works.map(work => <li key={work.id}>
      <span className="team-chat-note">{maskChatSecrets(work.id)}</span>
      <span>{states[work.state]}{work.outcome && <> · {outcomes[work.outcome]}</>}</span>
      {work.budgetMode !== undefined && <TeamBudgetNotice budgetMode={work.budgetMode} />}
      {work.outcome === 'UNKNOWN' && <p>{t('teamChat.work.unknownHint', { defaultValue: '请查证实际执行结果；不会自动重试。' })}</p>}
      {work.state === 'CANCELLING' && <p>{t('teamChat.work.cancelHint', { defaultValue: '取消请求不代表远端执行已经停止。' })}</p>}
      {work.usageOverReservation === true && <p role="status">{t('teamChat.work.usageOverReservation', { defaultValue: '模型报告的用量超出了预留额度。' })}</p>}
      <div className="team-chat-actions">
        {onInspectWork && <button type="button" onClick={() => onInspectWork(work.id)}>{t('teamChat.work.inspect', { defaultValue: '查证状态' })}</button>}
        {onRequestCancel && work.root !== false && work.state !== 'FINISHED' && work.state !== 'CANCELLING' && work.outcome !== 'UNKNOWN' && <button type="button" onClick={() => onRequestCancel(work.id)}>{t('teamChat.work.cancel', { defaultValue: '请求取消' })}</button>}
      </div>
    </li>)}</ul>
  </section>;
}
