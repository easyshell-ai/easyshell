import React, { useEffect, useMemo, useState } from 'react';
import { Alert, Button, Input, Spin, Empty, Tooltip, Dropdown, Modal, Tag, message, theme } from 'antd';
import { CheckOutlined, ExclamationCircleOutlined, PlusOutlined, SearchOutlined, FolderOutlined, MoreOutlined, CaretRightOutlined, ClockCircleOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { AiChatSession } from '../../../types';
import type { WorkspaceStatusSnapshot } from '../../../api/workspaceStatus';
import { chatTitle, maskChatSecrets } from '../../../utils/chatDisplay';
import { readRecentSessions, subscribeRecentSessions } from '../../../utils/recentSessions';
import type { ChatWorkAction, ChatWorkView } from '../../../api/work';
import { exportSessionMarkdown } from '../../../utils/sessionExport';
import { searchChatSessions, type ChatSessionSearchResult } from '../../../api/sessionSearch';
import './chat-workspace.css';

export interface SidebarSessionGroup {
  key: string;
  title: string;
  sessions: AiChatSession[];
  onSelect?: () => void;
  active?: boolean;
  disabled?: boolean;
  onNewChat?: () => void;
}

interface ChatSidebarProps {
  sessions: AiChatSession[];
  currentSessionId: string | null;
  accountId?: string | null;
  loadingSessions: boolean;
  onSelectSession: (id: string) => void;
  onNewChat: () => void;
  onDeleteSession: (id: string, cancelIncidentAskRunId?: string) => void;
  onUpdateSession?: (id: string, patch: { title?: string; archived?: boolean }) => void | Promise<void>;
  workStates?: Record<string, ChatWorkView>;
  onWorkAction?: (id: string, action: ChatWorkAction) => void;
  children?: React.ReactNode;
  groups?: SidebarSessionGroup[];
  runningSessionIds?: string[];
  workspaceStatus?: WorkspaceStatusSnapshot;
  workspaceStatusState?: 'loading' | 'ready' | 'error';
}

const maxElapsedSeconds = 7 * 86_400;

// Only the elapsed label ticks. After an hour its displayed precision is one minute.
function SessionElapsed({ startedAt }: { startedAt: number }) {
  const [now, setNow] = useState(Date.now);
  const seconds = Math.max(0, Math.floor((now - startedAt) / 1000));
  const minutes = Math.floor(seconds / 60);
  useEffect(() => {
    if (seconds > maxElapsedSeconds) return;
    const next = seconds < 3600 ? seconds + 1 : Math.min((minutes + 1) * 60, maxElapsedSeconds + 1);
    const delay = Math.min(60_000, startedAt + next * 1000 - now);
    const timer = window.setTimeout(() => setNow(Date.now()), delay);
    return () => window.clearTimeout(timer);
  }, [startedAt, now, seconds, minutes]);
  if (seconds > maxElapsedSeconds) return null;
  if (seconds < 60) return `${seconds}s`;
  if (minutes < 60) return `${minutes}m ${seconds % 60}s`;
  return `${Math.floor(minutes / 60)}h ${minutes % 60}m`;
}

const ChatSidebar: React.FC<ChatSidebarProps> = ({
  accountId = null,
  sessions, currentSessionId, loadingSessions, onSelectSession, onNewChat, onDeleteSession, onUpdateSession, workStates, onWorkAction, children, groups, runningSessionIds = [], workspaceStatus, workspaceStatusState,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [search, setSearch] = useState('');
  const [searchOpen, setSearchOpen] = useState(false);
  const term = searchOpen ? search.trim() : '';
  const request = useMemo(() => term ? { term } : null, [term]);
  const [hits, setHits] = useState<{ request: { term: string }; items: ChatSessionSearchResult[] | null }>();
  const items = request && hits?.request === request ? hits.items : undefined;
  const searchResults = items ?? [];
  const searchLoading = !!request && items === undefined;
  const searchFailed = items === null;
  const [expandedChildren, setExpandedChildren] = useState<Set<string>>(() => new Set());
  const [foldedProjects, setFoldedProjects] = useState<Set<string>>(() => new Set());
  const [renameTarget, setRenameTarget] = useState<AiChatSession | null>(null);
  const [renameValue, setRenameValue] = useState('');
  const [limits, setLimits] = useState<Record<string, number>>({});
  const [recent, setRecent] = useState(() => ({ accountId, entries: readRecentSessions(accountId) }));
  if (recent.accountId !== accountId) setRecent({ accountId, entries: readRecentSessions(accountId) });
  const recentEntries = recent.accountId === accountId ? recent.entries : [];
  const [sections, setSections] = useState<{ recent: boolean; projects: boolean; global: boolean }>(() => {
    try {
      const saved = JSON.parse(localStorage.getItem('easyshell-sidebar-sections') || 'null');
      return { recent: saved?.recent !== false, projects: saved?.projects !== false, global: saved?.global !== false };
    } catch { return { recent: true, projects: true, global: true }; }
  });
  useEffect(() => subscribeRecentSessions(accountId, () => {
    setRecent({ accountId, entries: readRecentSessions(accountId) });
  }), [accountId]);
  const unavailable = workspaceStatusState === 'error';
  const statusNotice = unavailable && <div role="status" className="workspace-clusters-status" style={{ color: token.colorTextTertiary }}>{t('workspace.statusUnavailable')}</div>;
  useEffect(() => {
    if (!request) return;
    const controller = new AbortController();
    const publish = (items: ChatSessionSearchResult[] | null) => {
      if (!controller.signal.aborted) setHits({ request, items });
    };
    const timer = window.setTimeout(() => {
      void searchChatSessions(request.term, controller.signal).then(response => {
        publish(response.code === 200 && Array.isArray(response.data) ? response.data : null);
      }, () => publish(null));
    }, 250);
    return () => { window.clearTimeout(timer); controller.abort(); };
  }, [request]);
  const closeSearch = () => { setSearchOpen(false); setSearch(''); setHits(undefined); };
  const toggleSection = (key: 'recent' | 'projects' | 'global') => {
    setSections(previous => {
      const next = { ...previous, [key]: !previous[key] };
      try { localStorage.setItem('easyshell-sidebar-sections', JSON.stringify(next)); } catch { /* optional preference */ }
      return next;
    });
  };
  const saveRename = () => {
    const title = renameValue.trim();
    if (!renameTarget || !title) return;
    void onUpdateSession?.(renameTarget.id, { title });
    setRenameTarget(null);
  };
  const exportSession = async (session: AiChatSession, includeChildren: boolean) => {
    try {
      await exportSessionMarkdown(session.id, includeChildren, t);
      message.success(t('workspace.exportDone'));
    } catch {
      message.error(t('workspace.exportFailed'));
    }
  };
  const statuses = new Map(workspaceStatus?.sessions.map(status => [status.sessionId, status]));
  const isChild = (session: AiChatSession) => !!(session.parentSessionId || statuses.get(session.id)?.parentSessionId);
  const childrenByParent = new Map<string, AiChatSession[]>();
  for (const session of sessions) {
    const parentId = session.parentSessionId || statuses.get(session.id)?.parentSessionId;
    if (session.archivedAt || !parentId) continue;
    const siblings = childrenByParent.get(parentId);
    if (siblings) siblings.push(session);
    else childrenByParent.set(parentId, [session]);
  }
  const toggleChildren = (sessionId: string) => setExpandedChildren(previous => {
    const next = new Set(previous);
    if (next.has(sessionId)) next.delete(sessionId); else next.add(sessionId);
    return next;
  });

  const roots = sessions.filter(session => !isChild(session));
  const activeRoots = roots.filter(session => !session.archivedAt);
  const archivedRoots = roots.filter(session => !!session.archivedAt);
  const recentStartedAt = new Map(recentEntries.map(entry => [entry.id, entry.at]));
  // Work updates include read receipts. Use them for membership, never for ordering.
  const isRecent = (session: AiChatSession) => {
    const state = workStates?.[session.id]?.state;
    return state === 'IN_WORK' || (state !== 'DONE' && recentStartedAt.has(session.id));
  };
  // Keep the last confirmed grouping while status is unavailable. Only a live
  // local reader can still confirm activity during the outage.
  const localRuns = new Set(runningSessionIds);
  const isRunning = (session: AiChatSession) => (unavailable && localRuns.has(session.id))
    || (statuses.get(session.id)?.active ?? localRuns.has(session.id));
  // Children stay reachable from the transcript's child panel, never as ordinary project roots.
  // Project sessions stay under their project; only global sessions use the cross-cutting
  // running/recent sections so a project conversation never disappears from its folder.
  const globalRoots = activeRoots.filter(session => session.workspaceClusterId == null);
  const runningSessions = globalRoots.filter(isRunning);
  const idleRecentSessions = globalRoots.filter(session => !isRunning(session) && isRecent(session));
  const renderSession = (session: AiChatSession, archived = false, depth = 0): React.ReactNode => {
    const status = statuses.get(session.id);
    const work = workStates?.[session.id];
    const running = isRunning(session);
    const stale = unavailable && running && !localRuns.has(session.id);
    const state = unavailable ? 'UNKNOWN' : status?.runStatus;
    const waiting = state === 'WAITING_INPUT';
    const incidentAsk = waiting && session.opsSession === 'INCIDENT' && status?.pendingAsk && status.turnStatus === 'WAITING_QUESTION'
      && !status.activeDescendantCount ? status.runId : null;
    const startedAt = status?.startedAtEpochMs ?? work?.startedAtEpochMs
      ?? (work?.startedAt ? Date.parse(work.startedAt) : recentStartedAt.get(session.id));
    const unread = session.id === currentSessionId ? 0 : (work?.aggregateUnreadCount ?? 0);
    const failed = session.id === currentSessionId ? 0 : (work?.aggregateFailedRunCount ?? 0);
    const hasUpdate = unread > 0 || failed > 0;
    const childSessions = childrenByParent.get(session.id) || [];
    const expanded = expandedChildren.has(session.id);
    const title = chatTitle(session, t('ai.chat.new_chat'));
    return <React.Fragment key={session.id}>
    <div className={`workspace-session${depth > 0 ? ' is-child' : ''}${currentSessionId === session.id ? ' is-active' : ''}`}
      style={{ marginLeft: depth > 0 ? 12 : undefined }}>
      {childSessions.length > 0
        ? <button type="button" className="workspace-child-toggle" aria-expanded={expanded}
            aria-label={t('workspace.toggleChildSessions')}
            onClick={() => toggleChildren(session.id)}>
            <CaretRightOutlined rotate={expanded ? 90 : 0} />
          </button>
        : <span className="workspace-child-toggle-spacer" aria-hidden="true" />}
      <button type="button" className="workspace-session-select" aria-current={currentSessionId === session.id ? 'page' : undefined} onClick={() => onSelectSession(session.id)} style={{ color: token.colorText }}>
        <span className="workspace-session-title" title={title}>{title}</span>{' '}
        {stale && <span role="img" title={t('workspace.statusUnavailable')} aria-label={t('workspace.runStatus.UNKNOWN')}>
          <ExclamationCircleOutlined aria-hidden="true" />
        </span>}
        {running && !stale && !waiting && <span className="workspace-session-running" title={t('workspace.runStatus.RUNNING')} aria-label={t('workspace.runStatus.RUNNING')}>
          <span className="workspace-running-dot" aria-hidden="true" />
          {startedAt ? <SessionElapsed key={startedAt} startedAt={startedAt} /> : null}
        </span>}
        {waiting && <span className="workspace-session-waiting" title={t('workspace.runStatus.WAITING_INPUT')}>
          <ClockCircleOutlined /><span>{t('workspace.waitingForYou')}</span>
        </span>}
        {!running && (state === 'COMPLETED' || state === 'FAILED') &&
          <span className="workspace-session-outcome" data-status={state} role="img"
            aria-label={t(`workspace.runStatus.${state}`)} title={t(`workspace.runStatus.${state}`)}>
            {state === 'COMPLETED' ? <CheckOutlined /> : <ExclamationCircleOutlined />}
          </span>}
        {hasUpdate && <span className="workspace-update-dot" role="img"
          aria-label={t('workspace.recentUpdate')} />}
        {depth > 0 && session.agentName && <span className="workspace-session-child-agent">{maskChatSecrets(session.agentName)}</span>}
      </button>
      <Dropdown trigger={['click']} menu={{ items: [
        ...(archived ? [
          { key: 'restore', label: t('workspace.restoreArchived'), onClick: () => onUpdateSession?.(session.id, { archived: false }) },
        ] : [
          { key: 'rename', label: t('workspace.rename'), onClick: () => { setRenameTarget(session); setRenameValue(session.titlePending ? '' : session.title); } },
          { key: 'export', label: t('workspace.export'), onClick: () => { void exportSession(session, false); } },
          { key: 'exportTree', label: t('workspace.exportTree'), onClick: () => { void exportSession(session, true); } },
          ...(isRecent(session) ? [{ key: 'done', label: t('workspace.markDone'), onClick: () => onWorkAction?.(session.id, 'DONE') }] : []),
          ...(work?.state === 'DONE' ? [{ key: 'reopen', label: t('workspace.reopenWork'), onClick: () => onWorkAction?.(session.id, 'REOPEN') }] : []),
          { key: 'archive', label: t('workspace.archive'), onClick: () => onUpdateSession?.(session.id, { archived: true }) },
        ]),
        { type: 'divider' as const },
        { key: 'delete', danger: true, label: t('common.delete'), onClick: () => Modal.confirm({
          title: t('chat.deleteConfirm'), okText: t('common.delete'), cancelText: t('common.cancel'),
          content: incidentAsk ? t('chat.deleteIncidentAsk') : undefined,
          okButtonProps: { danger: true },
          onOk: () => incidentAsk ? onDeleteSession(session.id, incidentAsk) : onDeleteSession(session.id),
        }) },
      ] }}>
        <Button type="text" size="small" aria-label={t('workspace.moreActions')} icon={<MoreOutlined />} className="workspace-session-more" style={{ color: token.colorTextTertiary }} />
      </Dropdown>
    </div>
    {expanded && childSessions.map(child => renderSession(child, archived, depth + 1))}
  </React.Fragment>;
  };
  const renderPage = (key: string, list: AiChatSession[], archived = false) => {
    const pageSize = 5;
    const selected = currentSessionId ? list.findIndex(session => session.id === currentSessionId) : -1;
    const minimum = Math.max(pageSize, selected + 1);
    const limit = limits[key] ?? pageSize;
    const resize = (count: number) => setLimits(previous => ({ ...previous, [key]: count }));
    // A deep link expands the list. Preserve that window when selecting another row.
    if (minimum > limit) {
      resize(minimum);
      return null;
    }
    return <>
      {list.slice(0, limit).map(session => renderSession(session, archived))}
      {limit < list.length && <Button type="link" size="small" onClick={() => resize(limit + pageSize)}>
        {t('workspace.loadMore')}
      </Button>}
      {limit > pageSize && list.length > pageSize && <Button type="link" size="small" disabled={limit <= minimum}
        onClick={() => resize(minimum)}>
        {t('workspace.showLess')}
      </Button>}
    </>;
  };
  const sessionGroups = (groups ?? [{ key: 'global', title: t('workspace.globalSessions'), sessions: roots }])
    .map(group => ({ ...group, sessions: group.sessions.filter(session => !isChild(session) && !session.archivedAt
      && (group.key !== 'global' || (!isRecent(session) && !isRunning(session)))) }));
  const projects = sessionGroups.filter(group => group.key !== 'global' && (group.sessions.length > 0 || !!group.onSelect));
  const globalGroup = sessionGroups.find(group => group.key === 'global');
  const globalFiltered = globalGroup?.sessions || [];
  const projectCount = projects.reduce((sum, group) => sum + group.sessions.length, 0);
  const renderGroup = (group: SidebarSessionGroup) => {
    const folded = foldedProjects.has(group.key);
    return <section key={group.key} className="workspace-project" aria-label={group.title}>
      {group.onSelect && <div className="workspace-project-heading">
        {group.sessions.length > 0 && <button type="button" className="workspace-child-toggle" aria-label={`${t('workspace.projects')}: ${group.title}`}
          aria-expanded={!folded} onClick={() => setFoldedProjects(previous => {
            const next = new Set(previous);
            if (next.has(group.key)) next.delete(group.key); else next.add(group.key);
            return next;
          })}>
          <CaretRightOutlined rotate={folded ? 0 : 90} />
        </button>}
        <button type="button" className="workspace-cluster-select" aria-pressed={group.active} disabled={group.disabled} onClick={group.onSelect}
          style={{ color: token.colorText, background: group.active ? token.colorFillQuaternary : undefined }}>
          <FolderOutlined aria-hidden="true" /><span>{group.title}</span>
        </button>
        {group.onNewChat && <Tooltip title={t('workspace.newChatInProject')}>
          <Button type="text" size="small" icon={<PlusOutlined />} aria-label={t('workspace.newChatInProject')}
            onClick={group.onNewChat} />
        </Tooltip>}
      </div>}
      {!group.onSelect && <div className="workspace-sidebar-label" style={{ color: token.colorTextTertiary }}>{group.title}</div>}
      <div className="workspace-project-sessions" hidden={folded}>
        {renderPage(group.key, group.sessions)}
      </div>
    </section>;
  };
  return (
    <div className="ai-chat-sidebar workspace-sidebar">
      <div className="workspace-sidebar-header">
        <Button className="workspace-new-chat" icon={<PlusOutlined />} block onClick={onNewChat}>{t('ai.chat.new_chat')}</Button>
        <button type="button" className="workspace-sidebar-search" aria-label={t('workspace.searchTitle')}
          onClick={() => { setSearch(''); setSearchOpen(true); }}>
          <SearchOutlined aria-hidden="true" />
          <span>{t('workspace.searchTitle')}</span>
        </button>
      </div>
      <div className="ai-chat-sidebar-list" style={{ overflowAnchor: 'none' }}>
        {runningSessions.length > 0 && <section className="workspace-sidebar-section" aria-label={t('workspace.runningSessions')}>
          <div className="workspace-sidebar-label workspace-running-label">
            {(!unavailable || runningSessions.some(session => localRuns.has(session.id))) && <span className="workspace-running-dot" aria-hidden="true" />}
            <span>{t('workspace.runningSessions')}</span>
            <span className="workspace-section-count">{runningSessions.length}</span>
          </div>
          <div className="workspace-sidebar-section-body">
            {runningSessions.map(session => renderSession(session))}
          </div>
        </section>}
        {idleRecentSessions.length > 0 && <section className="workspace-sidebar-section" aria-label={t('workspace.inProgress')}>
          <button type="button" className="workspace-section-toggle" aria-expanded={sections.recent}
            onClick={() => toggleSection('recent')}>
            <CaretRightOutlined className="workspace-disclosure-caret" rotate={sections.recent ? 90 : 0} />
            <span>{t('workspace.inProgress')}</span>
            <span className="workspace-section-count">{idleRecentSessions.length}</span>
          </button>
          {sections.recent && <div className="workspace-sidebar-section-body">
            {renderPage('recent', idleRecentSessions)}
          </div>}
        </section>}
        {(projects.length > 0 || !!children) && <section className="workspace-sidebar-section" aria-label={t('workspace.projects')}>
          <button type="button" className="workspace-section-toggle" aria-expanded={sections.projects}
            onClick={() => toggleSection('projects')}>
            <CaretRightOutlined className="workspace-disclosure-caret" rotate={sections.projects ? 90 : 0} />
            <span>{t('workspace.projects')}</span>
            <span className="workspace-section-count">{projectCount}</span>
          </button>
          {(sections.projects || unavailable) && <div className="workspace-sidebar-section-body">
            {sections.projects && children}
            {statusNotice}
            {sections.projects && (loadingSessions ? (
              <div style={{ textAlign: 'center', padding: 24 }}><Spin size="small" /></div>
            ) : projects.map(renderGroup))}
          </div>}
        </section>}
        {globalGroup && globalFiltered.length > 0 && <section className="workspace-sidebar-section" aria-label={t('workspace.globalSessions')}>
          <button type="button" className="workspace-section-toggle" aria-expanded={sections.global}
            onClick={() => toggleSection('global')}>
            <CaretRightOutlined className="workspace-disclosure-caret" rotate={sections.global ? 90 : 0} />
            <span>{t('workspace.globalSessions')}</span>
            <span className="workspace-section-count">{globalFiltered.length}</span>
          </button>
          {sections.global && <div className="workspace-sidebar-section-body">
            {loadingSessions ? (
              <div style={{ textAlign: 'center', padding: 24 }}><Spin size="small" /></div>
            ) : renderPage('global', globalFiltered)}
          </div>}
        </section>}
        {archivedRoots.length > 0 && <section className="workspace-project" aria-label={t('workspace.archived')}>
          <div className="workspace-sidebar-label" style={{ color: token.colorTextTertiary }}>{t('workspace.archived')}</div>
          {renderPage('archived', archivedRoots, true)}
        </section>}

      </div>
      {!projects.length && !children && statusNotice}
      <Modal open={searchOpen} title={t('workspace.searchTitle')}
        footer={null} width={620} onCancel={closeSearch} destroyOnHidden>
        <Input autoFocus allowClear className="workspace-search-modal-input" prefix={<SearchOutlined />}
          value={search} onChange={event => setSearch(event.target.value)}
          aria-label={t('workspace.searchTitle')}
          placeholder={t('workspace.searchHint')} />
        <p className="workspace-search-hint">{t('workspace.searchHint')}</p>
        <div className="workspace-search-results">
          {searchLoading && <div className="workspace-search-loading"><Spin size="small" /></div>}
          {!searchLoading && searchFailed && <Alert showIcon type="warning" title={t('workspace.searchFailed')} />}
          {!searchLoading && !searchFailed && search.trim() && searchResults.length === 0 && <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description={t('workspace.searchEmpty')} />}
          {!search.trim() && <div className="workspace-search-empty">{t('workspace.searchPrompt')}</div>}
          {searchResults.map(result => <button type="button" className="workspace-search-result" key={result.sessionId}
            onClick={() => { closeSearch(); onSelectSession(result.sessionId); }}>
            <div className="workspace-search-result-head">
              <span className="workspace-search-result-title">{chatTitle(result, t('ai.chat.new_chat'))}</span>
              {result.archived && <Tag>{t('workspace.archived')}</Tag>}
            </div>
            {result.snippet && <div className="workspace-search-result-snippet">{maskChatSecrets(result.snippet)}</div>}
          </button>)}
        </div>
      </Modal>
      <Modal open={!!renameTarget} title={t('workspace.renameTitle')} okText={t('common.save')} cancelText={t('common.cancel')}
        onCancel={() => setRenameTarget(null)} onOk={saveRename}>
        <Input value={renameValue} maxLength={128} onChange={event => setRenameValue(event.target.value)}
          aria-label={t('workspace.rename')} onPressEnter={saveRename} />
      </Modal>
    </div>
  );
};

export default ChatSidebar;
