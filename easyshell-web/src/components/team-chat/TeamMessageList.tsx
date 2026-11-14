import { useTranslation } from 'react-i18next';
import type { TeamMessage, TeamParticipant } from '../../types/aiTeam';
import MarkdownContent from '../MarkdownContent';
import { maskChatSecrets } from '../../utils/chatDisplay';
import './team-chat.css';

/** A reference only: the parent owns draft state and the eventual send request. */
export interface TeamReplyTarget { replyToMessageId: string; topicId: string | null }
export interface TeamMessageListProps {
  messages: readonly TeamMessage[];
  participants?: readonly TeamParticipant[];
  currentUserId?: string;
  onReply?: (target: TeamReplyTarget) => void;
}

export function TeamMessageList({ messages, participants = [], currentUserId, onReply }: TeamMessageListProps) {
  const { t } = useTranslation();
  const kinds = {
    TEXT: t('teamChat.message.text', { defaultValue: '消息' }),
    PROGRESS: t('teamChat.message.progress', { defaultValue: '进展记录' }),
    RESULT: t('teamChat.message.result', { defaultValue: '结果' }),
    PLAN_PROPOSAL: t('teamChat.message.plan', { defaultValue: '计划提议' }),
    DECISION_REFERENCE: t('teamChat.message.decision', { defaultValue: '决策引用' }),
  };
  if (!messages.length) return <p className="team-chat-empty">{t('teamChat.empty', { defaultValue: '暂无消息' })}</p>;
  return <ol className="team-chat-timeline" aria-label={t('teamChat.timeline', { defaultValue: '团队时间线' })}>
    {messages.map(message => {
      const legacy = message.provenance.type === 'LEGACY_UNATTRIBUTED';
      const sender = message.sender;
      const self = !legacy && sender?.kind === 'USER' && !!currentUserId && sender.userId === currentUserId;
      const name = legacy || !sender
        ? t('teamChat.unknownSource', { defaultValue: '来源未知' })
        : maskChatSecrets(sender.displayNameSnapshot ||
          (sender.kind === 'USER' ? sender.userId || t('teamChat.role.user', { defaultValue: '用户' })
            : sender.kind === 'AGENT' ? sender.agentIdentityId || t('teamChat.agent', { defaultValue: 'Agent' })
              : t('teamChat.system', { defaultValue: '系统' })));
      return <li key={message.id} className="team-chat-message" data-kind={message.kind} data-actor={legacy ? 'UNKNOWN' : sender?.kind || 'UNKNOWN'}>
        <article>
          <header className="team-chat-message-meta">
            <strong>{name}</strong>
            {self && <span>{t('teamChat.you', { defaultValue: '你' })}</span>}
            {!legacy && sender?.kind === 'AGENT' && <span>{t('teamChat.agent', { defaultValue: 'Agent' })}</span>}
            <span className="team-chat-kind">{kinds[message.kind]}</span>
            <time dateTime={message.createdAt}>{message.createdAt}</time>
          </header>
          {message.mentions.length > 0 && <ul className="team-chat-recipients" aria-label={t('teamChat.recipients', { defaultValue: '结构化收件人' })}>
            {message.mentions.map((mention, index) => {
              const participant = participants.find(p => p.id === mention.participantId && p.sessionId === message.sessionId);
              const label = participant
                ? participant.displayNameSnapshot || participant.userId || participant.agentIdentityId || participant.id
                : t('teamChat.unknownParticipant', { defaultValue: '未知参与者' });
              return <li key={`${mention.participantId}-${index}`} className="team-chat-recipient">
                <span>{maskChatSecrets(label)}</span>
                <span className="team-chat-note">{maskChatSecrets(mention.participantId)}</span>
                {participant?.state === 'LEFT' && <span>{t('teamChat.participant.left', { defaultValue: '已离开' })}</span>}
                {participant?.state === 'UNAVAILABLE' && <span>{t('teamChat.participant.unavailable', { defaultValue: '不可用' })}</span>}
              </li>;
            })}
          </ul>}
          {message.replyToMessageId && <p className="team-chat-note">{t('teamChat.replyReference', { defaultValue: '回复消息' })}: {maskChatSecrets(message.replyToMessageId)}</p>}
          <div className="team-chat-message-body"><MarkdownContent content={maskChatSecrets(message.content)} /></div>
          {onReply && <button type="button" onClick={() => onReply({ replyToMessageId: message.id, topicId: message.topicId })}>
            {t('teamChat.reply', { defaultValue: '回复' })}
          </button>}
        </article>
      </li>;
    })}
  </ol>;
}
