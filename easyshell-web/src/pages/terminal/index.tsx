import { useCallback, useEffect, useRef, useState } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import { Button, Space, Tag, Typography, theme, Tooltip } from 'antd';
import { ArrowLeftOutlined, CodeOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { SearchAddon } from '@xterm/addon-search';
import { useResponsive } from '../../hooks/useResponsive';
import TerminalInstance from './components/TerminalInstance';
import type { TerminalInstanceRef } from './components/TerminalInstance';
import TerminalTabs from './components/TerminalTabs';
import TerminalToolbar from './components/TerminalToolbar';
import SearchBar from './components/SearchBar';
import type { TerminalTab, ConnectionStatus } from './types';
import { statusConfig, terminalTheme } from './types';
import FileManager from './components/FileManager';
import './terminal.css';

let tabCounter = 1;

function createTab(agentId: string): TerminalTab {
  const id = crypto.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(36).slice(2, 11)}`;
  const label = `Terminal ${tabCounter++}`;
  return { id, label, agentId, status: 'connecting' };
}

const TerminalPage: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const { agentId } = useParams<{ agentId: string }>();
  const navigate = useNavigate();

  const [tabs, setTabs] = useState<TerminalTab[]>(() =>
    agentId ? [createTab(agentId)] : []
  );
  const [activeTabId, setActiveTabId] = useState<string>(() =>
    tabs.length > 0 ? tabs[0].id : ''
  );
  const [isFullscreen, setIsFullscreen] = useState(false);
  const [isFileManagerOpen, setIsFileManagerOpen] = useState(true);
  const [searchVisible, setSearchVisible] = useState(false);

  // Refs map for terminal instances
  const instanceRefs = useRef<Map<string, TerminalInstanceRef>>(new Map());
  const containerRef = useRef<HTMLDivElement>(null);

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
    if (!agentId || tabs.length >= 8) return;
    const newTab = createTab(agentId);
    setTabs(prev => [...prev, newTab]);
    setActiveTabId(newTab.id);
  }, [agentId, tabs.length]);

  const handleCloseTab = useCallback((tabId: string) => {
    setTabs(prev => {
      const newTabs = prev.filter(t => t.id !== tabId);
      if (newTabs.length === 0) {
        navigate(-1);
        return prev;
      }
      return newTabs;
    });
    if (activeTabId === tabId) {
      setTabs(prev => {
        const idx = prev.findIndex(t => t.id === tabId);
        const newActive = prev[idx > 0 ? idx - 1 : idx + 1];
        if (newActive) setActiveTabId(newActive.id);
        return prev;
      });
    }
    instanceRefs.current.delete(tabId);
  }, [activeTabId, navigate]);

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
        <Space size={8}>
          <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate(-1)} aria-label={t('common.back')} />
          <CodeOutlined style={{ color: token.colorPrimary }} />
          <Typography.Text strong>{!isMobile && t('terminal.title')}</Typography.Text>
          <Tag color="default" className="terminal-agent-tag">
            <Tooltip title={agentId}>
              <span>{agentId ? agentId.substring(0, 16) : ''}{agentId && agentId.length > 16 ? '…' : ''}</span>
            </Tooltip>
          </Tag>
        </Space>
        <span className="terminal-status" data-status={activeTab?.status || 'disconnected'}>
          <span className="terminal-status-dot" style={{ background: statusInfo.color }} />
          {t(statusInfo.textKey)}
        </span>
      </div>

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

        {isFileManagerOpen && agentId && (
          <FileManager
            agentId={agentId}
            visible={isFileManagerOpen}
            onClose={() => setIsFileManagerOpen(false)}
          />
        )}
      </div>
    </div>
  );
};

export default TerminalPage;
