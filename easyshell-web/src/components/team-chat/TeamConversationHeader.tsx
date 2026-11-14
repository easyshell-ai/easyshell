import { useTranslation } from 'react-i18next';
import type { TeamSession } from '../../types/aiTeam';
import { maskChatSecrets } from '../../utils/chatDisplay';
import './team-chat.css';

export interface TeamConversationHeaderProps { session: TeamSession }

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
  </header>;
}
