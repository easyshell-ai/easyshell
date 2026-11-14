import { useTranslation } from 'react-i18next';
import type { TeamSession } from '../../types/aiTeam';
import { TeamConversationHeader } from './TeamConversationHeader';
import { ParticipantPanel, type ParticipantPanelProps } from './ParticipantPanel';
import { TeamMessageList, type TeamMessageListProps } from './TeamMessageList';
import { TeamWorkStatus, type TeamWorkStatusProps } from './TeamWorkStatus';

export interface TeamConversationViewProps extends Omit<TeamMessageListProps, 'participants'>, ParticipantPanelProps, TeamWorkStatusProps {
  session: TeamSession;
  /** Presentation eligibility only; the backend authorizes cancellation. Defaults to false. */
  cancellationAvailable?: boolean;
}

/** Pure composition. No transport, synthetic activity, draft composer or session migration. */
export function TeamConversationView({ session, participants, messages, works, currentUserId, onReply, onAddress, onInspectWork, onRequestCancel, cancellationAvailable = false }: TeamConversationViewProps) {
  const { t } = useTranslation();
  const canDraft = session.qualification.messageStoreAvailable && !session.archivedAt;
  return <section className="team-chat">
    <TeamConversationHeader session={session} />
    <div className="team-chat-layout">
      <div className="team-chat-main">
        {session.qualification.historyReadable
          ? <TeamMessageList messages={messages} participants={participants} currentUserId={currentUserId} onReply={canDraft ? onReply : undefined} />
          : <p>{t('teamChat.historyUnavailable', { defaultValue: '历史暂不可读取' })}</p>}
        <TeamWorkStatus works={works} onInspectWork={onInspectWork} onRequestCancel={cancellationAvailable ? onRequestCancel : undefined} />
      </div>
      <ParticipantPanel participants={participants} onAddress={canDraft ? onAddress : undefined} />
    </div>
  </section>;
}
