import { Fragment, useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Input, Modal, Select, Space, Spin, Typography, type RefSelectProps } from 'antd';
import { SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getChatMcpConnections, getChatSkills } from '../../../api/extensions';
import { getKnowledgeBases } from '../../../api/customKnowledge';
import {
  getAvailableConnectors, isConnectorSelection, isQueryToken, MAX_CONNECTOR_QUERY_IDS, validConnectorQuery,
} from '../../../api/availableConnectors';
import { chatConnectorLabels } from '../../../i18n/chatConnectors';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { ComposerSheet, ComposerSheetOption } from './ComposerSheet';
import type { CatalogKind, ResourceChoice } from './useComposerDraft';

type Option = { value: string; label: string; selection?: string; queryIds?: string[] };
type SourceLabels = ReturnType<typeof chatConnectorLabels>;

async function loadOptions(kind: CatalogKind, signal: AbortSignal): Promise<Option[]> {
  if (kind === 'connector') {
    const response = await getAvailableConnectors(signal);
    if (response.code !== 200 || !Array.isArray(response.data)) throw new Error();
    // Only the index and masked name are exposed to Select and its accessibility tree.
    return response.data.flatMap((item, index) => {
      if (!isConnectorSelection(item?.selection) || typeof item.name !== 'string' || !item.name.trim()
        || !Array.isArray(item.queryIds)) return [];
      const queryIds = [...new Set(item.queryIds.filter(isQueryToken))];
      return queryIds.length ? [{ value: String(index), label: maskChatSecrets(item.name.trim()), selection: item.selection, queryIds }] : [];
    });
  }
  const response = kind === 'knowledge' ? await getKnowledgeBases()
    : kind === 'mcp' ? await getChatMcpConnections() : await getChatSkills();
  if (response.code !== 200 || !response.data) throw new Error();
  return response.data.filter(item => !('enabled' in item) || item.enabled)
    .map(item => ({ value: item.id, label: item.name }));
}

interface Catalog {
  kind?: CatalogKind;
  options?: Option[];
  error?: boolean;
  search: string;
  selected?: Option;
  query: string[];
}

function useCatalog(kind?: CatalogKind) {
  const [catalog, setCatalog] = useState<Catalog>({ kind, search: '', query: [] });
  if (kind !== catalog.kind) setCatalog({ kind, search: '', query: [] });
  useEffect(() => {
    if (!kind) return;
    const controller = new AbortController();
    const { signal } = controller;
    void loadOptions(kind, signal).then(options => {
      if (!signal.aborted) setCatalog(current => ({ ...current, options }));
    }).catch(() => {
      if (!signal.aborted) setCatalog(current => ({ ...current, error: true }));
    });
    return () => controller.abort();
  }, [kind]);

  const { options = [], selected, query, search, error } = catalog;
  const loading = !!kind && !catalog.options && !error;
  const choose = (value: string) => setCatalog(current => ({
    ...current, selected: current.options?.find(item => item.value === value), query: [],
  }));
  const filter = (search: string) => setCatalog(current => ({ ...current, search, selected: undefined, query: [] }));
  const toggle = (id: string) => setCatalog(current => ({
    ...current, query: current.query.includes(id) ? current.query.filter(token => token !== id) : [...current.query, id],
  }));
  let choice: ResourceChoice | undefined;
  if (kind && selected?.value) {
    const { value, label, selection, queryIds } = selected;
    if (kind !== 'connector') choice = { kind, value, label };
    else if (selection && validConnectorQuery(query) && query.every(id => queryIds?.includes(id))) {
      choice = { kind, value: selection, label, queryIds: query };
    }
  }
  return { options, selected, query, search, error, loading, choose, filter, toggle, choice };
}

export function QueryPreview({ ids, labels }: { ids: readonly string[]; labels: SourceLabels }) {
  return <span className="workspace-source-preview">
    {labels.preview} <bdi dir="ltr" translate="no">{ids.join(' ')}</bdi>
  </span>;
}

function QueryPicker({ tokens, query, toggle, labels }: {
  tokens: string[]; query: string[]; toggle: (id: string) => void; labels: SourceLabels;
}) {
  return <div className="workspace-source-query" role="group" aria-label={labels.choose}>
    <span>{labels.choose} ({query.length}/{MAX_CONNECTOR_QUERY_IDS})</span>
    <div className="workspace-source-tokens">
      {tokens.map(id => {
        const checked = query.includes(id);
        return <label key={id}>
          <input type="checkbox" checked={checked} disabled={!checked && !validConnectorQuery([...query, id])}
            onChange={() => toggle(id)} />
          <bdi dir="ltr" translate="no">{id}</bdi>
        </label>;
      })}
    </div>
    <div aria-live="polite">{query.length > 0 && <QueryPreview ids={query} labels={labels} />}</div>
  </div>;
}

function usePickerFocus(mobile: boolean, open: boolean, loading: boolean, afterClose: () => void) {
  const select = useRef<RefSelectProps>(null);
  const hint = useRef<HTMLElement | null>(null);
  const focusHint = useCallback((note: HTMLElement | null) => {
    hint.current = note;
    note?.focus({ preventScroll: true });
  }, []);
  const focusDesktop = useCallback(() => {
    const note = hint.current;
    const dialog = note?.closest('[role="dialog"]');
    const focused = document.activeElement;
    if (!note || !dialog || (dialog.contains(focused) && focused !== note && focused !== dialog)) return;
    if (!loading && select.current) select.current.focus({ preventScroll: true });
    else note.focus({ preventScroll: true });
  }, [loading]);
  useEffect(() => {
    if (mobile) return;
    if (!open && !hint.current) afterClose();
    // Loading can finish after the modal opens. Don't move focus if the user tabbed away.
    if (open && document.activeElement === hint.current) focusDesktop();
  }, [mobile, open, focusDesktop, afterClose]);
  return { select, focusHint, focusDesktop };
}

export default function ComposerResourcePicker({ mobile, kind, title, menu, onSelect, onClose, afterClose }: {
  mobile: boolean;
  kind?: CatalogKind;
  title: string;
  menu: ReactNode;
  onSelect: (choice: ResourceChoice) => void;
  onClose: () => void;
  afterClose: () => void;
}) {
  const { t, i18n } = useTranslation();
  const labels = chatConnectorLabels(i18n?.resolvedLanguage || i18n?.language);
  const { options, selected, query, search, error, loading, choose, filter, toggle, choice } = useCatalog(kind);
  const { select, focusHint, focusDesktop } = usePickerFocus(mobile, !!kind, loading, afterClose);
  const hint = kind === 'connector' ? labels.sharing : kind === 'mcp' ? t('workspace.composer.mcpApprovalHint')
    : kind === 'skill' ? t('workspace.composer.skillHint') : t('workspace.composer.knowledgeHint');
  const noSources = kind === 'connector' && !loading && !options.length;
  const placeholder = t('workspace.composer.selectResource');
  const queryPicker = selected?.queryIds && <QueryPicker tokens={selected.queryIds} query={query} toggle={toggle} labels={labels} />;
  const confirm = () => { if (choice) onSelect(choice); };

  if (!mobile) return <Modal open={!!kind} title={title} onCancel={onClose} afterClose={afterClose}
    focusable={{ focusTriggerAfterClose: false, trap: true }}
    afterOpenChange={visible => { if (visible) focusDesktop(); }}
    onOk={confirm} okText={t('common.confirm')} cancelText={t('common.cancel')}
    okButtonProps={{ disabled: !choice }} destroyOnHidden>
    <Space orientation="vertical" size={8} style={{ width: '100%' }}>
      <Typography.Text type="secondary"><span tabIndex={-1} ref={focusHint}>{hint}</span></Typography.Text>
      {error ? <Typography.Text role="alert" type="danger">{t('workspace.composer.loadFailed')}</Typography.Text>
        : noSources ? <Typography.Text role="status">{labels.empty}</Typography.Text>
        : <Select ref={select} aria-label={placeholder} showSearch optionFilterProp="label"
            style={{ width: '100%' }} loading={loading} disabled={loading}
            value={selected?.value} options={options.map(({ value, label }) => ({ value, label }))} onChange={choose}
            placeholder={placeholder} notFoundContent={t('workspace.composer.noResources')} />}
      {queryPicker}
    </Space>
  </Modal>;

  const term = search.trim().toLowerCase();
  const filtered = options.filter(option => option.label.toLowerCase().includes(term));
  return <ComposerSheet title={title} open={!!kind || !!menu} afterClose={afterClose} onClose={onClose}
    footer={kind && <Button type="primary" block disabled={!choice} onClick={confirm}>{t('common.confirm')}</Button>}>
    {!kind ? menu : <>
      <p className="workspace-composer-sheet-note" tabIndex={-1} ref={focusHint}>{hint}</p>
      {error ? <Alert type="error" title={t('workspace.composer.loadFailed')} />
        : noSources ? <p role="status" className="workspace-composer-sheet-note">{labels.empty}</p> : <>
          <Input className="workspace-composer-sheet-search" aria-label={placeholder} prefix={<SearchOutlined aria-hidden />}
            placeholder={placeholder} value={search} onChange={event => filter(event.target.value)} allowClear />
          {loading ? <Spin /> : filtered.map(option => (
            <Fragment key={option.value}>
              <ComposerSheetOption selected={option === selected} onClick={() => choose(option.value)}>
                {option.label}
              </ComposerSheetOption>
              {option === selected && queryPicker}
            </Fragment>
          ))}
          {!loading && !filtered.length && <p className="workspace-composer-sheet-note">{t('workspace.composer.noResources')}</p>}
        </>}
    </>}
  </ComposerSheet>;
}
