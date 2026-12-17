import { useEffect, useId, useRef, useState } from 'react';
import { Input, Modal, Spin, type InputRef } from 'antd';
import { ArrowRightOutlined, DesktopOutlined, MessageOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getHostList } from '../api/host';
import { searchChatSessions, type ChatSessionSearchResult } from '../api/sessionSearch';
import { maskChatSecrets } from '../utils/chatDisplay';
import type { Agent } from '../types';
import { workspaces } from './navigation';
import type { ChatResume } from './workspaceSlots';
import './WorkspaceSearch.css';

interface Props {
  onNavigate: (path: string) => void;
  onClose: () => void;
  resume: ChatResume | null;
}

interface Match {
  path: string;
  label: string;
  detail: string;
  type: 'page' | 'host' | 'chat';
}

const icons = { page: <ArrowRightOutlined />, host: <DesktopOutlined />, chat: <MessageOutlined /> };

export default function WorkspaceSearch({ onNavigate, onClose, resume }: Props) {
  const { t } = useTranslation();
  const input = useRef<InputRef>(null);
  const listId = useId();
  const [value, setValue] = useState('');
  const [active, setActive] = useState<string | null>(null);
  const [hosts, setHosts] = useState<Agent[] | null>();
  const [sessions, setSessions] = useState<{ query: string; items: ChatSessionSearchResult[] | null }>();
  const query = value.trim();
  const searching = !!query;

  // Fetch the host inventory at most once per dialog. Session results belong to one query only.
  useEffect(() => {
    if (!searching || hosts !== undefined) return;
    const controller = new AbortController();
    void getHostList(controller.signal).then(response => {
      if (!controller.signal.aborted) setHosts(response.code === 200 && Array.isArray(response.data) ? response.data : null);
    }).catch(() => { if (!controller.signal.aborted) setHosts(null); });
    return () => controller.abort();
  }, [searching, hosts]);

  useEffect(() => {
    if (!query) return;
    const controller = new AbortController();
    const timer = window.setTimeout(() => {
      void searchChatSessions(query, controller.signal).then(response => {
        if (!controller.signal.aborted) setSessions({ query, items: response.code === 200 && Array.isArray(response.data) ? response.data : null });
      }).catch(() => { if (!controller.signal.aborted) setSessions({ query, items: null }); });
    }, 250);
    return () => { window.clearTimeout(timer); controller.abort(); };
  }, [query]);

  const needle = query.toLowerCase();
  const contains = (text: string) => text.toLowerCase().includes(needle);
  const matches: Match[] = [];
  if (!searching && resume) matches.push({ ...resume, label: resume.title, detail: t('nav.rail.resume'), type: 'chat' });
  for (const mode of workspaces) {
    const group = t(mode.label);
    for (const { path, label, menuLabel } of mode.items) {
      const name = t(label);
      if (contains(`${name} ${group} ${path}`) || (menuLabel && contains(t(menuLabel)))) {
        matches.push({ path, label: name, detail: name === group ? '' : group, type: 'page' });
      }
    }
  }
  const results = sessions?.query === query ? sessions.items : undefined;
  if (searching) {
    // Keep a broad host match from burying chat hits in a large inventory.
    let hostCount = 0;
    for (const host of hosts ?? []) {
      if (!contains(`${host.hostname} ${host.ip} ${host.id}`)) continue;
      matches.push({ path: `/host/${encodeURIComponent(host.id)}`, label: host.hostname || host.id,
        detail: host.ip, type: 'host' });
      if (++hostCount === 12) break;
    }
    for (const session of results ?? []) {
      matches.push({ path: `/ai/chat?session=${encodeURIComponent(session.sessionId)}`, type: 'chat',
        label: maskChatSecrets(session.title || t('ai.chat.new_chat')),
        detail: session.archived ? t('workspace.archived') : t('nav.ai_chat') });
    }
  }
  const busy = searching && (hosts === undefined || results === undefined);
  const failed = searching && (hosts === null || results === null);
  const index = Math.max(0, matches.findIndex(item => item.path === active));
  const selected = matches[index];
  const optionId = selected ? `${listId}-${index}` : undefined;
  useEffect(() => {
    if (optionId) document.getElementById(optionId)?.scrollIntoView?.({ block: 'nearest' });
  }, [optionId, query]);

  return <Modal open title={t('nav.rail.all')} width={560} footer={null} onCancel={onClose}
    className="es-switcher" afterOpenChange={open => { if (open) input.current?.focus(); }}>
    <Input ref={input} prefix={<SearchOutlined />} suffix={busy && <Spin size="small" />}
      role="combobox" aria-controls={listId} aria-expanded aria-autocomplete="list" aria-activedescendant={optionId}
      placeholder={t('nav.rail.search')} aria-label={t('nav.rail.search')} value={value} maxLength={128}
      onChange={event => { setValue(event.target.value); setActive(null); }}
      onKeyDown={event => {
        if (event.nativeEvent.isComposing || !selected) return;
        if (event.key === 'Enter') {
          event.preventDefault();
          onNavigate(selected.path);
        } else if (event.key === 'ArrowUp' || event.key === 'ArrowDown') {
          event.preventDefault();
          const delta = event.key === 'ArrowUp' ? -1 : 1;
          setActive(matches[(index + delta + matches.length) % matches.length].path);
        }
      }} />
    <div id={listId} role="listbox" aria-label={t('nav.rail.all')} className="es-switcher-list">
      {matches.map(({ path, label, detail, type }, i) => <div role="option" id={`${listId}-${i}`} key={path}
        aria-selected={index === i} onClick={() => onNavigate(path)}>
        {icons[type]}<span>{label}</span><small>{detail}</small>
      </div>)}
    </div>
    {failed && <div role="status">{hosts === null ? `${t('nav.host')}: ${t('common.requestFailed')}` : t('workspace.searchFailed')}</div>}
    {!failed && !busy && !selected && <div role="status">{t('nav.rail.empty')}</div>}
  </Modal>;
}
