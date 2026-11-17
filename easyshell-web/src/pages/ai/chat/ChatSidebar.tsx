import React, { useState } from 'react';
import { Button, Input, Spin, Empty, Popconfirm, Tooltip, theme } from 'antd';
import { PlusOutlined, DeleteOutlined, SearchOutlined, FolderOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { AiChatSession } from '../../../types';
import type { WorkspaceStatusSnapshot } from '../../../api/workspaceStatus';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import './chat-workspace.css';

export interface SidebarSessionGroup {
  key: string;
  title: string;
  sessions: AiChatSession[];
  onSelect?: () => void;
  active?: boolean;
  disabled?: boolean;
}

interface ChatSidebarProps {
  sessions: AiChatSession[];
  currentSessionId: string | null;
  loadingSessions: boolean;
  onSelectSession: (id: string) => void;
  onNewChat: () => void;
  onDeleteSession: (id: string) => void;
  children?: React.ReactNode;
  groups?: SidebarSessionGroup[];
  runningSessionIds?: string[];
  workspaceStatus?: WorkspaceStatusSnapshot;
  workspaceStatusState?: 'loading' | 'ready' | 'error';
}

const ChatSidebar: React.FC<ChatSidebarProps> = ({
  sessions, currentSessionId, loadingSessions, onSelectSession, onNewChat, onDeleteSession, children, groups, runningSessionIds = [], workspaceStatus, workspaceStatusState,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [search, setSearch] = useState('');
  const matches = (session: AiChatSession) => maskChatSecrets(session.title).toLocaleLowerCase().includes(search.trim().toLocaleLowerCase());
  const statuses = new Map(workspaceStatus?.sessions.map(status => [status.sessionId, status]));
  const isChild = (session: AiChatSession) => !!(session.parentSessionId || statuses.get(session.id)?.parentSessionId);
  const roots = sessions.filter(session => !isChild(session));
  const isRunning = (session: AiChatSession) => workspaceStatusState === 'error' ? false
    : workspaceStatus ? statuses.get(session.id)?.active === true : runningSessionIds.includes(session.id);
  // Children stay reachable from the transcript's child panel, never as ordinary project roots.
  const runningSessions = roots.filter(session => isRunning(session) && matches(session));
  const renderSession = (session: AiChatSession) => (
    <div key={session.id} className="workspace-session" style={{ background: currentSessionId === session.id ? token.colorFillSecondary : undefined, borderRadius: token.borderRadius }}>
      <button type="button" className="workspace-session-select" aria-current={currentSessionId === session.id ? 'page' : undefined} onClick={() => onSelectSession(session.id)} style={{ color: token.colorText }}>
        <span className="workspace-session-title">{maskChatSecrets(session.title)}</span>{' '}
        {workspaceStatusState === 'ready' && statuses.has(session.id) && statuses.get(session.id)?.aggregateRunStatus !== 'IDLE' && <span className="workspace-session-date">
          {t(`workspace.runStatus.${statuses.get(session.id)?.aggregateRunStatus}`)}
        </span>}
        <span className="workspace-session-date" style={{ color: token.colorTextTertiary }}>{session.updatedAt}</span>
      </button>
      <Popconfirm title={t('chat.deleteConfirm')} onConfirm={() => onDeleteSession(session.id)} okText={t('common.delete')} cancelText={t('common.cancel')}>
        <Tooltip title={t('common.delete')}><Button type="text" size="small" aria-label={t('common.delete')} icon={<DeleteOutlined />} className="workspace-session-delete" style={{ color: token.colorTextTertiary }} /></Tooltip>
      </Popconfirm>
    </div>
  );
  const sessionGroups = (groups ?? [{ key: 'global', title: t('workspace.globalSessions'), sessions: roots }])
    .map(group => ({ ...group, sessions: group.sessions.filter(session => !isChild(session) && !isRunning(session)) }));
  return (
    <div className="ai-chat-sidebar workspace-sidebar" style={{ background: token.colorBgLayout, borderRight: `1px solid ${token.colorBorderSecondary}` }}>
      <div className="workspace-sidebar-header">
        <Button icon={<PlusOutlined />} block onClick={onNewChat} style={{ background: token.colorBgContainer, boxShadow: 'none' }}>{t('ai.chat.new_chat')}</Button>
        <Input variant="borderless" prefix={<SearchOutlined />} allowClear value={search} onChange={event => setSearch(event.target.value)}
          aria-label={t('workspace.searchSessions', { defaultValue: '搜索会话' })}
          placeholder={t('workspace.searchSessions', { defaultValue: '搜索会话' })} style={{ marginTop: token.marginSM }} />
      </div>
      <div className="ai-chat-sidebar-list">
        {runningSessions.length > 0 && <section aria-label={t('workspace.inProgress')}>
          <div className="workspace-sidebar-label" style={{ color: token.colorTextTertiary }}>{t('workspace.inProgress')}</div>
          {runningSessions.map(renderSession)}
        </section>}
        {children}
        {workspaceStatusState === 'error' && <div role="status" className="workspace-clusters-status" style={{ color: token.colorTextTertiary }}>{t('workspace.statusUnavailable')}</div>}
        {loadingSessions ? (
          <div style={{ textAlign: 'center', padding: 24 }}><Spin size="small" /></div>
        ) : sessionGroups.map(group => <section key={group.key} className="workspace-project" aria-label={group.title}>
          {group.key === 'global' ? !group.onSelect && <div className="workspace-sidebar-label" style={{ color: token.colorTextTertiary }}>{group.title}</div>
            : group.key === sessionGroups.find(item => item.key !== 'global')?.key && <div className="workspace-sidebar-label" style={{ color: token.colorTextTertiary }}>{t('workspace.projects')}</div>}
          {group.onSelect && <button type="button" className="workspace-cluster-select" aria-pressed={group.active} disabled={group.disabled} onClick={group.onSelect}
            style={{ color: token.colorText, background: group.active ? token.colorFillQuaternary : undefined }}>
            <FolderOutlined aria-hidden="true" /><span>{group.title}</span>
          </button>}
          {group.key !== 'global' && !group.onSelect && <div className="workspace-sidebar-label" style={{ color: token.colorTextTertiary }}>{group.title}</div>}
          <div className={group.key === 'global' ? undefined : 'workspace-project-sessions'}>
            {group.sessions.filter(matches).map(renderSession)}
            {group.sessions.filter(matches).length === 0 && <div className="workspace-group-empty" style={{ color: token.colorTextTertiary }}>
              {search.trim() ? t('workspace.noMatchingSessions') : t('chat.noConversations')}
            </div>}
          </div>
        </section>)}
        {!loadingSessions && search.trim() && !roots.some(matches) && <Empty description={t('workspace.noMatchingSessions')} image={Empty.PRESENTED_IMAGE_SIMPLE} />}
      </div>
    </div>
  );
};

export default ChatSidebar;
