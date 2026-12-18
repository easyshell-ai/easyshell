import { useCallback, useEffect, useId, useRef, useState, useSyncExternalStore } from 'react';
import { DownOutlined, LockOutlined, SearchOutlined } from '@ant-design/icons';
import { Button, ConfigProvider, Input, Modal, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import type { SiteQueryResult, SiteRecord } from '../../../api/chatEvidence';
import { retrieveKnowledge } from '../../../api/knowledge';
import request, { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { useEvidenceLabels } from '../../../i18n/chatEvidence';
import { normalizeLanguage, type SupportedLanguage } from '../../../i18n/localeResources';
import type { ApiResponse } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { isReferenceValue, type ReferenceKind } from '../../../utils/chatResources';
import { occurrenceInstant, viewerZone, zoneTime } from '../../../utils/timeZone';
import { ComposerSheet } from './ComposerSheet';
import { useEvidenceRead } from './evidenceSource';
import translations from './referencePicker.json';
import './reference-picker.css';

type Copy = typeof translations['en-US'];
const copy: Record<SupportedLanguage, Copy> = translations;

// eslint-disable-next-line react-refresh/only-export-components -- The composer uses the picker's own menu and chip labels.
export function referencePickerLabels(language: string) {
  const { add, record, block, readOnly } = copy[normalizeLanguage(language)];
  return { add, record, block, readOnly };
}

type Choice = { kind: ReferenceKind; value: string; label: string };
interface Props {
  open: boolean;
  mobile: boolean;
  onSelect: (choice: Choice) => void;
  onClose: () => void;
  afterClose: () => void;
}

const prefixes = { OPS_INCIDENT: 'ops:', OPS_PLAN: 'ops_plan:', SECURITY_SCAN: 'security_scan:' };
// The composer chooses the message field or the menu trigger in afterClose.
const focusable = { focusTriggerAfterClose: false, trap: true };
const pageSize = 10;
const maxPages = 5;
type Domain = keyof typeof prefixes;
type Source = Domain | 'local';
type Period = { kind: 'TODAY' | 'YESTERDAY' } | { kind: 'RANGE'; from: string; toExclusive: string };
type Row = { choice: Choice; instant?: string | null; detail?: string };
type Page = { rows: Row[]; next?: string; partial: boolean };
type Activity = SiteRecord & { updatedAt?: string; eventAt?: string };

function periodFor(kind: Period['kind'], zone: string): Period {
  if (kind !== 'RANGE') return { kind };
  // Shift calendar dates, not instants: the viewer's week can cross a DST boundary.
  const today = zoneTime(new Date().toISOString(), zone).slice(0, 10);
  const date = (days: number) => new Date(Date.parse(today) + days * 86400000).toISOString().slice(0, 10);
  return { kind, from: date(-6), toExclusive: date(1) };
}

function plainLabel(value: unknown) {
  if (typeof value !== 'string') return '';
  const text = maskChatSecrets(value)
    .replace(/[\p{Cc}\p{Cf}\s]+/gu, ' ')
    .replace(/\b(?:local|external|project|experience|ops|ops_plan|security_scan):[\w.~-]+(?::[\w.~-]+)*/gi, '')
    .replace(/#?\d{9,}|[\w-]{24,}/g, '')
    .trim();
  return text.length > 120 ? `${text.slice(0, 119)}…` : text;
}

async function records(domain: Domain, period: Period, zone: string, cursor: string | undefined,
  labels: Copy, signal: AbortSignal): Promise<Page> {
  const criteria = domain === 'OPS_PLAN' ? { basis: 'CURRENT' } : { basis: 'STARTED_IN_PERIOD', period };
  const response = await request.post<never, ApiResponse<SiteQueryResult>>('/v1/ai/activity/search', {
    domain, ...criteria, zone, limit: pageSize, ...(cursor && { cursor }),
  }, { signal });
  const result = response.data;
  if (response.code !== 200 || !Array.isArray(result?.items) || result.coverage === 'UNAVAILABLE'
    || (result.domain != null && result.domain !== domain) || (result.basis != null && result.basis !== criteria.basis)
    || (result.zone != null && result.zone !== zone)) throw new Error();
  const rows: Row[] = [];
  for (const item of result.items.slice(0, pageSize) as (Activity | null)[]) {
    if (typeof item?.ref !== 'string' || !item.ref.startsWith(prefixes[domain]) || !isReferenceValue('record', item.ref)
      || (item.domain != null && item.domain !== domain) || item.coverage === 'UNAVAILABLE'
      || (domain === 'OPS_PLAN' && item.status === 'DELETED')) continue;
    const time = domain === 'OPS_PLAN' ? item.updatedAt
      : domain === 'SECURITY_SCAN' ? item.admittedAt ?? item.startedAt : item.startedAt ?? item.eventAt;
    const label = plainLabel(item.title) || labels[domain];
    rows.push({ choice: { kind: 'record', value: item.ref, label }, instant: occurrenceInstant(time) });
  }
  const next = result.nextCursor;
  return { rows, partial: result.coverage === 'PARTIAL',
    next: typeof next === 'string' && /^[\w-]{1,128}$/.test(next) ? next : undefined };
}

async function sections(term: string, labels: Copy, signal: AbortSignal): Promise<Page> {
  const response = await retrieveKnowledge(term, undefined, signal);
  const result = response.data;
  if (response.code !== 200 || !Array.isArray(result?.items) || result.coverage === 'UNAVAILABLE'
    || result.status === 'UNAVAILABLE') throw new Error();
  const rows: Row[] = [];
  for (const hit of result.items.slice(0, pageSize)) {
    // System manuals are also stored locally. Never offer experience, session or connector hits.
    if (typeof hit?.blockRef !== 'string' || !isReferenceValue('block', hit.blockRef)
      || !['LOCAL', 'SYSTEM', 'local'].includes(hit.source) || hit.readable === false
      || hit.status === 'UNAVAILABLE' || 'connectorId' in hit || 'sessionId' in hit) continue;
    const heading = Array.isArray(hit.headingPath) ? plainLabel(hit.headingPath.at(-1)) : '';
    const title = plainLabel(hit.title);
    const section = `${labels.block} ${hit.blockRef.split(':').at(-1)}`;
    const label = heading || title || section;
    const detail = [plainLabel(hit.baseName), title !== label && title, section !== label && section].filter(Boolean).join(' · ');
    rows.push({ choice: { kind: 'block', value: hit.blockRef, label }, detail, instant: occurrenceInstant(hit.createdAt) });
  }
  return { rows, partial: result.coverage === 'PARTIAL' };
}

function initialState(open: boolean, epoch: number, source: Source = 'OPS_INCIDENT', period: Period = { kind: 'TODAY' }) {
  return { open, epoch, source, period, zone: viewerZone(), pages: [] as Page[], selected: '', filter: '', query: '', term: '' };
}

// The menu's Enter key can otherwise activate the modal's newly focused close button.
function focusNote(note: HTMLParagraphElement | null) {
  note?.focus({ preventScroll: true });
}

export default function ReferencePicker({ open, mobile, onSelect, onClose, afterClose }: Props) {
  const { t, i18n } = useTranslation();
  const labels = copy[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const evidence = useEvidenceLabels();
  const group = useId();
  const typeSelect = useRef<HTMLSelectElement>(null);
  const restorePending = useRef(false);
  const finishClose = useCallback(() => {
    if (open || !restorePending.current) return;
    restorePending.current = false;
    afterClose();
  }, [open, afterClose]);
  useEffect(() => {
    if (open) restorePending.current = true;
    // Escape during entry can destroy the portal before Ant fires its close callback.
    else if (!typeSelect.current) finishClose();
  }, [open, finishClose]);
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const [state, setState] = useState(() => initialState(open, epoch));
  // Discard accumulated pages and the selected identity before another opening or account can use them.
  if (state.open !== open || state.epoch !== epoch) setState(initialState(open, epoch));
  const { source, period, zone, query, term, pages, filter, selected } = state;
  const local = source === 'local';
  const cursor = pages.at(-1)?.next;
  const load = useCallback((signal: AbortSignal) => source === 'local'
    ? sections(term, labels, signal) : records(source, period, zone, cursor, labels, signal),
  [source, period, zone, cursor, labels, term]);
  const { data, loading, error, reload } = useEvidenceRead(load, open && (!local || !!term));
  const loaded = data ? [...pages, data] : pages;
  const rows = new Map<string, Row>();
  for (const page of loaded) {
    for (const row of page.rows) rows.set(row.choice.value, row);
  }
  const needle = filter.trim().toLowerCase();
  const visible = [...rows.values()].filter(({ choice, detail }) =>
    choice.label.toLowerCase().includes(needle) || detail?.toLowerCase().includes(needle));
  const choice = visible.find(row => row.choice.value === selected)?.choice;
  const more = data?.next && loaded.length < maxPages && !pages.some(page => page.next === data.next);
  const partial = loaded.some(page => page.partial) || (data?.next && !more);
  const confirm = () => {
    if (!open || !choice || epoch !== getSessionEpoch()) return;
    onSelect(choice);
  };
  const search = () => {
    if (!query.trim() || loading) return;
    if (query.trim() === term) reload();
    setState({ ...state, term: query.trim(), selected: '', filter: '' });
  };
  const body = <div className="reference-picker">
    <p className="reference-picker-note" tabIndex={-1} ref={mobile ? undefined : focusNote}>
      <LockOutlined aria-hidden /> {labels.readOnly}
    </p>
    <div className="reference-picker-fields">
      <div className="reference-picker-select">
        <select ref={typeSelect} aria-label={labels.type} value={source}
          onChange={event => setState(initialState(open, epoch, event.target.value as Source, period))}>
          {(['OPS_INCIDENT', 'OPS_PLAN', 'SECURITY_SCAN', 'local'] as const).map(key =>
            <option key={key} value={key}>{labels[key]}</option>)}
        </select>
        <DownOutlined aria-hidden />
      </div>
      {!local && source !== 'OPS_PLAN' && <div className="reference-picker-select">
        <select aria-label={labels.period} value={period.kind}
          onChange={event => setState(initialState(open, epoch, source, periodFor(event.target.value as Period['kind'], zone)))}>
          {(['TODAY', 'YESTERDAY', 'RANGE'] as const).map(key => <option key={key} value={key}>{labels[key]}</option>)}
        </select>
        <DownOutlined aria-hidden />
      </div>}
    </div>
    {local && <div className="reference-picker-search">
      <Input aria-label={labels.query} placeholder={labels.query} maxLength={256} allowClear value={query}
        onChange={event => setState({ ...state, query: event.target.value, term: '', selected: '', filter: '' })}
        onPressEnter={event => {
          if (event.nativeEvent.isComposing) return;
          event.preventDefault();
          search();
        }} />
      <Button icon={<SearchOutlined aria-hidden />} aria-label={labels.search}
        disabled={!query.trim() || loading} onClick={search} />
    </div>}
    {(!local || rows.size > 1) && <Input aria-label={labels.filter} placeholder={labels.filter} prefix={<SearchOutlined aria-hidden />}
      value={filter} allowClear onChange={event => setState({ ...state, filter: event.target.value, selected: '' })} />}
    {visible.length > 0 && <div className="reference-picker-list" role="radiogroup" aria-label={labels[source]}>
      {visible.map(({ choice: option, detail, instant }) => (
        <label className="reference-picker-row" key={option.value}>
          <input type="radio" name={group} checked={selected === option.value}
            onChange={() => setState({ ...state, selected: option.value })} />
          <span>
            <bdi>{option.label}</bdi>
            {detail && <small><bdi>{detail}</bdi></small>}
            {instant && <small><time dateTime={instant}>{zoneTime(instant, zone)}</time></small>}
          </span>
        </label>
      ))}
    </div>}
    <div role="status" className="reference-picker-status">
      {loading ? <><Spin size="small" /> {t('common.loading')}</>
        : local && !term ? labels.hint
          : partial ? evidence.more
            : !error && !visible.length ? (local ? evidence.noMatches : evidence.noRecords) : null}
    </div>
    {error && <div role="alert" className="reference-picker-error">
      {t('workspace.composer.loadFailed')} <Button onClick={reload}>{t('common.retry')}</Button>
    </div>}
    {more && <Button type="text" block onClick={() => setState({ ...state, pages: loaded })}>
      {t('workspace.loadMore')}
    </Button>}
  </div>;

  return mobile
    ? <ConfigProvider drawer={{ focusable }}>
      <ComposerSheet title={labels.add} open={open} onClose={onClose} afterClose={finishClose}
        footer={<Button type="primary" block disabled={!choice} onClick={confirm}>{t('common.confirm')}</Button>}>
        {body}
      </ComposerSheet>
    </ConfigProvider>
    : <Modal open={open} title={labels.add} centered destroyOnHidden onCancel={onClose} onOk={confirm}
      afterOpenChange={visible => { if (visible) typeSelect.current?.focus({ preventScroll: true }); }}
      focusable={focusable} afterClose={finishClose}
      closable={{ 'aria-label': t('common.close') }} okButtonProps={{ disabled: !choice }}
      okText={t('common.confirm')} cancelText={t('common.cancel')}>
      {body}
    </Modal>;
}
