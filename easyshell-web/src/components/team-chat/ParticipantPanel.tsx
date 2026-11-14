import { useTranslation } from 'react-i18next';
import type { TeamMention, TeamParticipant } from '../../types/aiTeam';
import { maskChatSecrets } from '../../utils/chatDisplay';
import './team-chat.css';

export interface ParticipantPanelProps {
  participants: readonly TeamParticipant[];
  onAddress?: (mention: TeamMention) => void;
}

export function ParticipantPanel({ participants, onAddress }: ParticipantPanelProps) {
  const { t } = useTranslation();
  const roles = {
    USER: t('teamChat.role.user', { defaultValue: '用户' }),
    COORDINATOR: t('teamChat.role.coordinator', { defaultValue: '协调者' }),
    EXPERT: t('teamChat.role.expert', { defaultValue: '专家' }),
    RESOURCE_REPRESENTATIVE: t('teamChat.role.resource', { defaultValue: '资源代表' }),
  };
  const states = {
    ACTIVE: t('teamChat.participant.active', { defaultValue: '已加入' }),
    LEFT: t('teamChat.participant.left', { defaultValue: '已离开' }),
    UNAVAILABLE: t('teamChat.participant.unavailable', { defaultValue: '不可用' }),
  };
  return <aside className="team-chat-participants" aria-label={t('teamChat.participants', { defaultValue: '参与者' })}>
    <h3>{t('teamChat.participants', { defaultValue: '参与者' })}</h3>
    <ul>{participants.map(p => <li key={p.id}>
      <span className="team-chat-participant-name">{maskChatSecrets(p.displayNameSnapshot || p.userId || p.agentIdentityId || p.id)}</span>
      <span className="team-chat-note">{roles[p.role]} · {states[p.state]}</span>
      {onAddress && p.state === 'ACTIVE' && p.role !== 'RESOURCE_REPRESENTATIVE' && <button type="button" onClick={() => onAddress({ participantId: p.id, purpose: 'ADDRESS' })}>
        {t('teamChat.address', { defaultValue: '指定接收人' })}
      </button>}
    </li>)}</ul>
  </aside>;
}
