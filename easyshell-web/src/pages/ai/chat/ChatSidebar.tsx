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
  onDeleteSession: (id: string) => void;
  onUpdateSession?: (id: string, patch: { title?: string; archived?: boolean }) => void | Promise<void>;
  workStates?: Record<string, ChatWorkView>;
  onWorkAction?: (id: string, action: ChatWorkAction) => void;
  children?: React.ReactNode;
  groups?: SidebarSessionGroup[];
  runningSessionIds?: string[];
  workspaceStatus?: WorkspaceStatusSnapshot;
  workspaceStatusState?: 'loading' | 'ready' | 'error';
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
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => subscribeRecentSessions(accountId, () => {
    setRecent({ accountId, entries: readRecentSessions(accountId) });
  }), [accountId]);
  const unavailable = workspaceStatusState === 'error';
  const statusNotice = unavailable && <div role="status" className="workspace-clusters-status" style={{ color: token.colorTextTertiary }}>{t('workspace.statusUnavailable')}</div>;
  const hasRunning = runningSessionIds.length > 0 || (!unavailable && !!workspaceStatus?.sessions.some(status => status.active));
  useEffect(() => {
    if (!hasRunning) return;
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [hasRunning]);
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
  const formatElapsed = (startedAt: number | null | undefined) => {
    if (!startedAt) return '';
    const seconds = Math.max(0, Math.floor((now - startedAt) / 1000));
    if (seconds > 7 * 86400) return '';
    if (seconds < 60) return `${seconds}s`;
    const minutes = Math.floor(seconds / 60);
    if (minutes < 60) return `${minutes}m ${seconds % 60}s`;
    return `${Math.floor(minutes / 60)}h ${minutes % 60}m`;
  };
  const DEFAULT_SESSION_LIMIT = 5;
  const limited = (key: string, list: AiChatSession[]) => {
    const currentIndex = currentSessionId ? list.findIndex(session => session.id === currentSessionId) : -1;
    const limit = Math.max(limits[key] ?? DEFAULT_SESSION_LIMIT, currentIndex + 1);
    return { visible: list.slice(0, limit), hasMore: list.length > limit,
      expanded: (limits[key] ?? DEFAULT_SESSION_LIMIT) > DEFAULT_SESSION_LIMIT };
  };
  const showLess = (key: string) => setLimits(previous => ({ ...previous, [key]: DEFAULT_SESSION_LIMIT }));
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
    if (!session.archivedAt && parentId) childrenByParent.set(parentId, [...(childrenByParent.get(parentId) || []), session]);
  }
  const toggleChildren = (sessionId: string) => setExpandedChildren(previous => {
    const next = new Set(previous);
    if (next.has(sessionId)) next.delete(sessionId); else next.add(sessionId);
    return next;
  });

  const roots = sessions.filter(session => !isChild(session));
  const activeRoots = roots.filter(session => !session.archivedAt);
  const archivedRoots = roots.filter(session => !!session.archivedAt);
  const localRecentIds = recentEntries.map(entry => entry.id);
  const serverInWork = Object.values(workStates || {}).filter(item => item.state === 'IN_WORK').map(item => item.sessionId);
  const candidateRecentIds = [...new Set([...localRecentIds, ...serverInWork])]
    .filter(id => workStates?.[id]?.state !== 'DONE');
  const recentIds = candidateRecentIds;
  const recentSet = new Set(recentIds);
  const recentStartedAt = new Map(recentEntries.map(entry => [entry.id, entry.at]));
  const recentSessions = recentIds.map(id => activeRoots.find(session => session.id === id))
    .filter((session): session is AiChatSession => !!session);
  // Keep the last confirmed grouping while status is unavailable. Only a live
  // local reader can still confirm activity during the outage.
  const localRuns = new Set(runningSessionIds);
  const isRunning = (session: AiChatSession) => (unavailable && localRuns.has(session.id))
    || (statuses.get(session.id)?.active ?? localRuns.has(session.id));
  // Children stay reachable from the transcript's child panel, never as ordinary project roots.
  // Project sessions stay under their project; only global sessions use the cross-cutting
  // running/recent sections so a project conversation never disappears from its folder.
  const visibleRecentSessions = recentSessions.filter(session => session.workspaceClusterId == null);
  const runningSessions = activeRoots.filter(isRunning).filter(session => session.workspaceClusterId == null);
  const runningSet = new Set(runningSessions.map(session => session.id));
  const idleRecentSessions = visibleRecentSessions.filter(session => !isRunning(session));
  const recentPage = limited('recent', idleRecentSessions);
  const renderSession = (session: AiChatSession, archived = false, depth = 0): React.ReactNode => {
    const status = statuses.get(session.id);
    const work = workStates?.[session.id];
    const running = isRunning(session);
    const stale = unavailable && running && !localRuns.has(session.id);
    const state = unavailable ? 'UNKNOWN' : status?.runStatus;
    const waiting = state === 'WAITING_INPUT';
    const started = work?.startedAtEpochMs ?? (work?.startedAt ? Date.parse(work.startedAt) : undefined);
    const elapsed = running && !stale ? formatElapsed(status?.startedAtEpochMs ?? started ?? recentStartedAt.get(session.id)) : '';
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
          {elapsed}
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
          ...((work?.state === 'IN_WORK' || (work?.state !== 'DONE' && recentSet.has(session.id))) ? [{ key: 'done', label: t('workspace.markDone'), onClick: () => onWorkAction?.(session.id, 'DONE') }] : []),
          ...(work?.state === 'DONE' ? [{ key: 'reopen', label: t('workspace.reopenWork'), onClick: () => onWorkAction?.(session.id, 'REOPEN') }] : []),
          { key: 'archive', label: t('workspace.archive'), onClick: () => onUpdateSession?.(session.id, { archived: true }) },
        ]),
        { type: 'divider' as const },
        { key: 'delete', danger: true, label: t('common.delete'), onClick: () => Modal.confirm({
          title: t('chat.deleteConfirm'), okText: t('common.delete'), cancelText: t('common.cancel'),
          okButtonProps: { danger: true }, onOk: () => onDeleteSession(session.id),
        }) },
      ] }}>
        <Button type="text" size="small" aria-label={t('workspace.moreActions')} icon={<MoreOutlined />} className="workspace-session-more" style={{ color: token.colorTextTertiary }} />
      </Dropdown>
    </div>
    {expanded && childSessions.map(child => renderSession(child, archived, depth + 1))}
  </React.Fragment>;
  };
  const sessionGroups = (groups ?? [{ key: 'global', title: t('workspace.globalSessions'), sessions: roots }])
    .map(group => ({ ...group, sessions: group.sessions.filter(session => !isChild(session) && !session.archivedAt
      && (group.key !== 'global' || (!recentSet.has(session.id) && !runningSet.has(session.id)))) }));
  const allProjects = sessionGroups.filter(group => group.key !== 'global');
  const projects = allProjects.map(group => ({ ...group, filtered: group.sessions }))
    .filter(group => group.filtered.length > 0 || !!group.onSelect);
  const globalGroup = sessionGroups.find(group => group.key === 'global');
  const globalFiltered = globalGroup?.sessions || [];
  const projectCount = allProjects.reduce((sum, group) => sum + group.sessions.length, 0);
  const renderGroup = (group: typeof allProjects[number] & { filtered?: typeof roots }) => {
    const filtered = group.filtered ?? group.sessions;
    const page = limited(group.key, filtered);
    const folded = foldedProjects.has(group.key);
    return <section key={group.key} className="workspace-project" aria-label={group.title}>
      {group.onSelect && <div className="workspace-project-heading">
        {filtered.length > 0 && <button type="button" className="workspace-child-toggle" aria-label={`${t('workspace.projects')}: ${group.title}`}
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
        {page.visible.map(session => renderSession(session))}
        {page.hasMore && <Button type="link" size="small" onClick={() => setLimits(prev => ({ ...prev, [group.key]: (prev[group.key] ?? DEFAULT_SESSION_LIMIT) + 5 }))}>
          {t('workspace.loadMore')}
        </Button>}
        {page.expanded && <Button type="link" size="small" onClick={() => showLess(group.key)}>
          {t('workspace.showLess')}
        </Button>}
      </div>
    </section>;
  };
  const globalPage = limited('global', globalFiltered);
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
            {recentPage.visible.map(session => renderSession(session))}
            {recentPage.hasMore && <Button type="link" size="small" onClick={() => setLimits(prev => ({ ...prev, recent: (prev.recent ?? DEFAULT_SESSION_LIMIT) + 5 }))}>
              {t('workspace.loadMore')}
            </Button>}
            {recentPage.expanded && <Button type="link" size="small" onClick={() => showLess('recent')}>
              {t('workspace.showLess')}
            </Button>}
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
            ) : projects.map(group => renderGroup(group)))}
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
            ) : <>
              {globalPage.visible.map(session => renderSession(session))}
              {globalPage.hasMore && <Button type="link" size="small" onClick={() => setLimits(prev => ({ ...prev, global: (prev.global ?? DEFAULT_SESSION_LIMIT) + 5 }))}>
                {t('workspace.loadMore')}
              </Button>}
              {globalPage.expanded && <Button type="link" size="small" onClick={() => showLess('global')}>
                {t('workspace.showLess')}
              </Button>}
              {globalFiltered.length === 0 && <div className="workspace-group-empty" style={{ color: token.colorTextTertiary }}>
                {t('chat.noConversations')}
              </div>}
            </>}
          </div>}
        </section>}
        {archivedRoots.length > 0 && <section className="workspace-project" aria-label={t('workspace.archived')}>
          <div className="workspace-sidebar-label" style={{ color: token.colorTextTertiary }}>{t('workspace.archived')}</div>
          {(() => {
            const filtered = archivedRoots;
            const page = limited('archived', filtered);
            return <>
              {page.visible.map(session => renderSession(session, true))}
              {page.hasMore && <Button type="link" size="small" onClick={() => setLimits(prev => ({ ...prev, archived: (prev.archived ?? DEFAULT_SESSION_LIMIT) + 5 }))}>
                {t('workspace.loadMore')}
              </Button>}
              {page.expanded && <Button type="link" size="small" onClick={() => showLess('archived')}>
                {t('workspace.showLess')}
              </Button>}
            </>;
          })()}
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
        onCancel={() => setRenameTarget(null)} onOk={() => {
          const title = renameValue.trim();
          if (!renameTarget || !title) return;
          void onUpdateSession?.(renameTarget.id, { title });
          setRenameTarget(null);
        }}>
        <Input value={renameValue} maxLength={128} onChange={event => setRenameValue(event.target.value)}
          aria-label={t('workspace.rename')} onPressEnter={() => {
            const title = renameValue.trim();
            if (!renameTarget || !title) return;
            void onUpdateSession?.(renameTarget.id, { title });
            setRenameTarget(null);
          }} />
      </Modal>
    </div>
  );
};

export default ChatSidebar;
