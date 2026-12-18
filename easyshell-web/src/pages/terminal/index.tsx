import { useCallback, useEffect, useRef, useState } from 'react';
import { useParams, useNavigate, useSearchParams } from 'react-router-dom';
import { Alert, Button, Drawer, Tag, Tooltip } from 'antd';
import { ArrowLeftOutlined, DesktopOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { SearchAddon } from '@xterm/addon-search';
import { useResponsive } from '../../hooks/useResponsive';
import { getHostDetail } from '../../api/host';
import type { Agent } from '../../types';
import { takeManualTerminalDraft, type ManualTerminalDraft } from '../../utils/manualTerminalDraft';
import TerminalInstance from './components/TerminalInstance';
import type { TerminalInstanceRef } from './components/TerminalInstance';
import TerminalTabs from './components/TerminalTabs';
import TerminalToolbar from './components/TerminalToolbar';
import SearchBar from './components/SearchBar';
import type { TerminalTab, ConnectionStatus } from './types';
import { MAX_TABS, statusConfig, terminalTheme } from './types';
import FileManager from './components/FileManager';
import './terminal.css';

function createTab(agentId: string, number: number): TerminalTab {
  const id = crypto.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(36).slice(2, 11)}`;
  const label = `Terminal ${number}`;
  return { id, label, agentId, status: 'connecting' };
}

const TerminalPage: React.FC = () => {
  const { agentId } = useParams<{ agentId: string }>();
  return <HostTerminal key={agentId} agentId={agentId} />;
};

const HostTerminal = ({ agentId }: { agentId: string | undefined }) => {
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const [host, setHost] = useState<Agent | null>(null);
  const [manualDraft, setManualDraft] = useState<ManualTerminalDraft | null>(() =>
    takeManualTerminalDraft(agentId ?? '', searchParams.get('manualDraft')),
  );

  const nextTabNumber = useRef(2);
  const [tabs, setTabs] = useState<TerminalTab[]>(() =>
    agentId ? [createTab(agentId, 1)] : []
  );
  const [activeTabId, setActiveTabId] = useState<string>(() =>
    tabs.length > 0 ? tabs[0].id : ''
  );
  const [draftTabId] = useState(activeTabId);
  const [isFullscreen, setIsFullscreen] = useState(false);
  // On a phone the file manager takes the full workbench width; start with the terminal visible.
  // A pasted remediation draft also starts full-width so long scripts stay readable.
  const [isFileManagerOpen, setIsFileManagerOpen] = useState(
    () => !isMobile && !searchParams.has('manualDraft'),
  );
  const [searchVisible, setSearchVisible] = useState(false);

  // Refs map for terminal instances
  const instanceRefs = useRef<Map<string, TerminalInstanceRef>>(new Map());
  const containerRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!agentId) return undefined;
    let cancelled = false;
    void getHostDetail(agentId)
      .then(response => {
        if (!cancelled && response.code === 200 && response.data?.id === agentId) setHost(response.data);
      })
      .catch(() => { /* Header falls back to the agent id. */ });
    return () => { cancelled = true; };
  }, [agentId]);

  useEffect(() => {
    if (!searchParams.has('manualDraft')) return;
    const next = new URLSearchParams(searchParams);
    next.delete('manualDraft');
    setSearchParams(next, { replace: true });
  }, [searchParams, setSearchParams]);

  const setInstanceRef = useCallback((tabId: string) => (ref: TerminalInstanceRef | null) => {
    if (ref) {
      instanceRefs.current.set(tabId, ref);
    } else {
      instanceRefs.current.delete(tabId);
    }
  }, []);

  const getActiveSearchAddon = useCallback((): SearchAddon | null => {
    if (!activeTabId) return null;
    return instanceRefs.current.get(activeTabId)?.searchAddon ?? null;
  }, [activeTabId]);

  // Tab management
  const handleAddTab = useCallback(() => {
    if (!agentId || tabs.length >= MAX_TABS) return;
    const newTab = createTab(agentId, nextTabNumber.current++);
    setTabs(prev => [...prev, newTab]);
    setActiveTabId(newTab.id);
  }, [agentId, tabs.length]);

  const handleCloseTab = useCallback((tabId: string) => {
    const index = tabs.findIndex(tab => tab.id === tabId);
    if (index < 0) return;
    if (tabs.length === 1) {
      navigate(-1);
      return;
    }
    setTabs(prev => prev.filter(tab => tab.id !== tabId));
    if (tabId === draftTabId) setManualDraft(null);
    if (activeTabId === tabId) {
      setActiveTabId(tabs[index > 0 ? index - 1 : 1].id);
    }
  }, [activeTabId, draftTabId, navigate, tabs]);

  const handleRenameTab = useCallback((tabId: string, newLabel: string) => {
    setTabs(prev => prev.map(t => t.id === tabId ? { ...t, label: newLabel } : t));
  }, []);

  const handleStatusChange = useCallback((tabId: string, status: ConnectionStatus) => {
    setTabs(prev => prev.map(t => t.id === tabId ? { ...t, status } : t));
  }, []);

  // Fullscreen
  const handleToggleFullscreen = useCallback(() => {
    if (!document.fullscreenElement) {
      containerRef.current?.requestFullscreen();
      setIsFullscreen(true);
    } else {
      document.exitFullscreen();
      setIsFullscreen(false);
    }
  }, []);

  useEffect(() => {
    const handler = () => setIsFullscreen(!!document.fullscreenElement);
    document.addEventListener('fullscreenchange', handler);
    return () => document.removeEventListener('fullscreenchange', handler);
  }, []);

  // Keyboard shortcuts
  useEffect(() => {
    const handler = (e: KeyboardEvent) => {
      if (e.ctrlKey && e.shiftKey && e.key === 'F') {
        e.preventDefault();
        setSearchVisible(v => !v);
      }
    };
    window.addEventListener('keydown', handler);
    return () => window.removeEventListener('keydown', handler);
  }, []);

  // Toolbar handlers
  const handleCopy = useCallback(() => {
    const instance = activeTabId ? instanceRefs.current.get(activeTabId) : null;
    instance?.copySelection();
  }, [activeTabId]);

  const handlePaste = useCallback(() => {
    const instance = activeTabId ? instanceRefs.current.get(activeTabId) : null;
    instance?.pasteFromClipboard();
  }, [activeTabId]);

  const handleToggleSearch = useCallback(() => {
    setSearchVisible(v => !v);
  }, []);

  const handleToggleFiles = useCallback(() => {
    setIsFileManagerOpen(v => !v);
  }, []);

  // Get active tab status for header display
  const activeTab = tabs.find(t => t.id === activeTabId);
  const statusInfo = statusConfig[activeTab?.status || 'disconnected'];
  const hostTitle = host?.hostname || host?.id || agentId;
  const hostMeta = [host?.ip, host?.os, host?.arch].filter(Boolean).join(' · ') || agentId || t('terminal.connectingHost');

  return (
    <div
      ref={containerRef}
      style={{
        display: 'flex',
        flexDirection: 'column',
        height: 'var(--es-content-inner-height)',
        minHeight: 0,
        background: isFullscreen ? terminalTheme.background : undefined,
      }}
    >
      {/* Compact header: host identity + connection state only. */}
      <div className="terminal-page-head">
        <div className="terminal-host-block">
          <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate('/terminal')} aria-label={t('common.back')} />
          <span className="terminal-host-avatar"><DesktopOutlined /></span>
          <div className="terminal-host-copy">
            <div className="terminal-host-name">
              <strong>{hostTitle || t('terminal.title')}</strong>
              <Tag color="default" className="terminal-agent-tag">
                <Tooltip title={agentId}>
                  <span>{agentId ? agentId.substring(0, 14) : ''}{agentId && agentId.length > 14 ? '…' : ''}</span>
                </Tooltip>
              </Tag>
            </div>
            <span className="terminal-host-meta">{hostMeta}</span>
          </div>
        </div>
        <span className="terminal-status" data-status={activeTab?.status || 'disconnected'}>
          <span className="terminal-status-dot" style={{ background: statusInfo.color }} />
          {t(statusInfo.textKey)}
        </span>
      </div>

      {manualDraft && (
        <Alert
          type="warning"
          showIcon
          closable
          className="terminal-manual-draft"
          title={t('terminal.manualDraft.title')}
          description={t('terminal.manualDraft.description')}
          onClose={() => setManualDraft(null)}
        />
      )}

      {/* One integrated tab-toolbar strip: a single add button lives in the tabs. */}
      <div className="terminal-strip">
        <div className="terminal-strip-tabs">
          <TerminalTabs
            tabs={tabs}
            activeTabId={activeTabId}
            onTabChange={setActiveTabId}
            onTabClose={handleCloseTab}
            onTabAdd={handleAddTab}
            onTabRename={handleRenameTab}
          />
        </div>
        <TerminalToolbar
          onToggleFiles={handleToggleFiles}
          onSearch={handleToggleSearch}
          onToggleFullscreen={handleToggleFullscreen}
          onCopy={handleCopy}
          onPaste={handlePaste}
          isFullscreen={isFullscreen}
          isFileManagerOpen={isFileManagerOpen}
        />
      </div>

      {/* Terminal area + File manager share one rounded workbench. */}
      <div className="terminal-workbench">
        <div className="terminal-canvas">
          {tabs.map(tab => (
            <TerminalInstance
              key={tab.id}
              ref={setInstanceRef(tab.id)}
              tabId={tab.id}
              agentId={tab.agentId}
              isActive={tab.id === activeTabId}
              initialDraft={tab.id === draftTabId ? manualDraft?.content : undefined}
              onStatusChange={handleStatusChange}
            />
          ))}
          {/* Search overlay */}
          <SearchBar
            getSearchAddon={getActiveSearchAddon}
            visible={searchVisible}
            onClose={() => setSearchVisible(false)}
          />
        </div>

        {isFileManagerOpen && agentId && !isMobile && (
          <FileManager
            agentId={agentId}
            visible={isFileManagerOpen}
            onClose={() => setIsFileManagerOpen(false)}
            hostLabel={host ? [hostTitle, host.ip].filter(Boolean).join(' · ') || agentId : undefined}
          />
        )}
      </div>

      {isFileManagerOpen && agentId && isMobile && (
        <Drawer
          open={isFileManagerOpen}
          onClose={() => setIsFileManagerOpen(false)}
          placement="right"
          width="100%"
          closable={false}
          styles={{ body: { padding: 0 } }}
        >
          <FileManager
            agentId={agentId}
            visible={isFileManagerOpen}
            onClose={() => setIsFileManagerOpen(false)}
            hostLabel={[hostTitle, host?.ip].filter(Boolean).join(' · ') || agentId}
          />
        </Drawer>
      )}
    </div>
  );
};

export default TerminalPage;
