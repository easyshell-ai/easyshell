import { useTranslation } from 'react-i18next';
import type { TeamSession } from '../../types/aiTeam';
import { maskChatSecrets } from '../../utils/chatDisplay';
import './team-chat.css';

export interface TeamConversationHeaderProps { session: TeamSession }

/** Unknown wire values remain unknown, including responses from newer servers. */
export function TeamBudgetNotice({ budgetMode }: { budgetMode?: unknown }) {
  const { t } = useTranslation();
  return <div className="team-chat-note" data-budget-mode={budgetMode === 'ACTUAL_USAGE' || budgetMode === 'STRICT' ? budgetMode : 'UNKNOWN'}>
    <p>{budgetMode === 'ACTUAL_USAGE'
      ? t('teamChat.budget.actualUsage', { defaultValue: '预算模式：实际用量' })
      : budgetMode === 'STRICT'
        ? t('teamChat.budget.strict', { defaultValue: '预算模式：严格预留' })
        : t('teamChat.budget.unknown', { defaultValue: '预算模式：服务端尚未报告，无法确定费用约束。' })}</p>
    {budgetMode === 'ACTUAL_USAGE' && <p role="alert">{t('teamChat.budget.actualUsageWarning', { defaultValue: '实际用量模式：输入 token 数与最终费用事前未知；每项团队分析最多调用模型 4 次。供应商可能不返回 usage，用量可能不完整；预留 token 为 0 不代表零费用。' })}</p>}
  </div>;
}

export function TeamConversationHeader({ session }: TeamConversationHeaderProps) {
  const { t } = useTranslation();
  const q = session.qualification;
  return <header className="team-chat-header">
    <h2>{maskChatSecrets(session.title || t('teamChat.untitled', { defaultValue: '团队会话' }))}</h2>
    {session.archivedAt && <p>{t('teamChat.archived', { defaultValue: '已归档' })}</p>}
    <dl className="team-chat-qualification">
      {([
        ['historyReadable', t('teamChat.history', { defaultValue: '历史读取' })],
        ['messageStoreAvailable', t('teamChat.messageStore', { defaultValue: '消息存储' })],
        ['conversationAvailable', t('teamChat.conversation', { defaultValue: '对话能力' })],
        ['executionAvailable', t('teamChat.execution', { defaultValue: '执行能力' })],
      ] as const).map(([key, label]) => <div key={key} data-qualification={key}>
        <dt>{label}</dt><dd>{q[key]
          ? t('teamChat.available', { defaultValue: '可用' })
          : t('teamChat.unavailable', { defaultValue: '不可用' })}</dd>
      </div>)}
    </dl>
    {q.reason && <p className="team-chat-note">{maskChatSecrets(q.reason)}</p>}
    <TeamBudgetNotice budgetMode={q.budgetMode ?? session.budgetMode} />
  </header>;
}
