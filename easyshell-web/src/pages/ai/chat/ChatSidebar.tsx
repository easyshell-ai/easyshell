import React from 'react';
import { Button, Spin, Empty, Popconfirm, Tooltip, theme } from 'antd';
import { PlusOutlined, DeleteOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { AiChatSession } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import './chat-workspace.css';

interface ChatSidebarProps {
  sessions: AiChatSession[];
  currentSessionId: string | null;
  loadingSessions: boolean;
  onSelectSession: (id: string) => void;
  onNewChat: () => void;
  onDeleteSession: (id: string) => void;
}

const ChatSidebar: React.FC<ChatSidebarProps> = ({
  sessions, currentSessionId, loadingSessions, onSelectSession, onNewChat, onDeleteSession,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  return (
    <div className="ai-chat-sidebar workspace-sidebar" style={{ background: token.colorBgLayout, borderRight: `1px solid ${token.colorBorderSecondary}` }}>
      <div className="workspace-sidebar-header">
        <Button icon={<PlusOutlined />} block onClick={onNewChat} style={{ background: token.colorBgContainer, boxShadow: 'none' }}>{t('ai.chat.new_chat')}</Button>
        <div className="workspace-sidebar-label" style={{ color: token.colorTextTertiary }}>{t('workspace.recentChats', { defaultValue: '最近对话' })}</div>
      </div>
      <div className="ai-chat-sidebar-list">
        {loadingSessions ? (
          <div style={{ textAlign: 'center', padding: 24 }}><Spin size="small" /></div>
        ) : sessions.length === 0 ? (
          <Empty description={t('chat.noConversations')} image={Empty.PRESENTED_IMAGE_SIMPLE} />
        ) : sessions.map(session => (
          <div key={session.id} className="workspace-session" style={{ background: currentSessionId === session.id ? token.colorFillSecondary : undefined, borderRadius: token.borderRadius }}>
            <button type="button" className="workspace-session-select" aria-current={currentSessionId === session.id ? 'page' : undefined} onClick={() => onSelectSession(session.id)} style={{ color: token.colorText }}>
              <span className="workspace-session-title">{maskChatSecrets(session.title)}</span>{' '}
              <span className="workspace-session-date" style={{ color: token.colorTextTertiary }}>{session.updatedAt}</span>
            </button>
            <Popconfirm title={t('chat.deleteConfirm')} onConfirm={() => onDeleteSession(session.id)} okText={t('common.delete')} cancelText={t('common.cancel')}>
              <Tooltip title={t('common.delete')}><Button type="text" size="small" aria-label={t('common.delete')} icon={<DeleteOutlined />} className="workspace-session-delete" style={{ color: token.colorTextTertiary }} /></Tooltip>
            </Popconfirm>
          </div>
        ))}
      </div>
    </div>
  );
};

export default ChatSidebar;
