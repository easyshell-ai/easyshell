import { useCallback, useEffect, useImperativeHandle, useLayoutEffect, useRef, useState, useSyncExternalStore, type Ref } from 'react';
import { Button, Drawer, Empty, Modal, Spin } from 'antd';
import { ArrowLeftOutlined, ApiOutlined, PlusOutlined, ReloadOutlined, RightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { useGuardedClose } from '../../../components/form/useDraftClose';
import {
  connectorError, listConnectors, manageConnector, publishedVersions, type Action, type Connector, type Trial,
} from '../../../api/connectorManagement';
import { explain, useConnectorLabels } from './labels';
import ConnectorSummary from './ConnectorSummary';
import ConnectorEditor from './ConnectorEditor';
import ConnectorDetails from './ConnectorDetails';
import './connectors.css';

type Screen = { page: 'list'; source?: never } | { page: 'edit'; source?: Connector } | { page: 'detail'; source: Connector };

// Ant's focus lock redirects after focus leaves. Wrap before the browser scrolls the page behind the drawer.
function wrapTab(this: HTMLElement, event: KeyboardEvent) {
  if (event.key !== 'Tab' || event.defaultPrevented || event.ctrlKey || event.altKey || event.metaKey) return;
  const stops = Array.from(this.querySelectorAll<HTMLElement>('button, input, textarea, summary, a[href], [tabindex]'))
    .filter(node => node.tabIndex >= 0 && !node.matches(':disabled') && node.checkVisibility?.() !== false);
  const first = stops[0];
  const last = stops.at(-1);
  if (!first || !last) return;
  if (event.shiftKey ? event.target === first || event.target === this : event.target === last) {
    event.preventDefault();
    (event.shiftKey ? last : first).focus();
  }
}

function Session({ ref, close }: { ref: Ref<() => void>; close: () => void }) {
  const { t } = useTranslation();
  const l = useConnectorLabels();
  const [rows, setRows] = useState<Connector[]>([]);
  const [screen, setScreen] = useState<Screen>({ page: 'list' });
  const { page, source } = screen;
  const [action, setAction] = useState<Action['kind'] | 'load' | undefined>('load');
  const [failure, setFailure] = useState<string>();
  const [listFailed, setListFailed] = useState(false);
  const [notice, setNotice] = useState('');
  const [trial, setTrial] = useState<Trial>();
  const [publicationMismatch, setPublicationMismatch] = useState(false);
  const request = useRef<AbortController | null>(null);
  const publication = useRef<AbortController | null>(null);
  const content = useRef<HTMLDivElement>(null);
  const focusRow = useRef<number>(-1);
  const [visit, setVisit] = useState(0);
  const [dirty, setDirty] = useState(false);
  const [modal, holder] = Modal.useModal();
  const leave = useGuardedClose(true, dirty, action === 'save', (next: () => void) => next(), modal.confirm);
  useImperativeHandle(ref, () => () => leave(close), [leave, close]);
  const current = rows.find(row => row.id === source?.id);
  const conflict = failure === 'EXTERNAL_VERSION_CONFLICT' || (source && source.version !== current?.version);
  const locked = !!conflict || listFailed;

  useEffect(() => {
    const drawer = content.current?.closest<HTMLElement>('.knowledge-connectors');
    drawer?.addEventListener('keydown', wrapTab);
    return () => drawer?.removeEventListener('keydown', wrapTab);
  }, []);

  const load = useCallback(async (previous?: Connector, reason?: string) => {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    try {
      const next = await listConnectors(controller.signal);
      if (controller.signal.aborted) return;
      setRows(next);
      setListFailed(false);
      const fresh = next.find(row => row.id === previous?.id);
      if (previous && fresh?.version === previous.version) {
        setScreen(old => old.page === 'detail' ? { page: 'detail', source: fresh } : old);
      }
      setFailure(reason);
    } catch (error) {
      if (controller.signal.aborted) return;
      setListFailed(true);
      setFailure(reason ?? connectorError(error));
    } finally {
      if (!controller.signal.aborted) {
        request.current = null;
        setAction(undefined);
      }
    }
  }, []);

  useEffect(() => {
    const timer = window.setTimeout(() => void load(), 0);
    return () => {
      window.clearTimeout(timer);
      request.current?.abort();
      publication.current?.abort();
    };
  }, [load]);

  useLayoutEffect(() => {
    if (!visit) return;
    const target = content.current?.querySelectorAll<HTMLElement>('.kc-list button')[focusRow.current];
    (target ?? content.current?.querySelector<HTMLElement>('input[required], [data-start]') ?? content.current)?.focus();
  }, [visit]);

  function navigate(next: Screen) {
    publication.current?.abort();
    setDirty(false);
    setPublicationMismatch(false);
    focusRow.current = next.page === 'list' ? rows.findIndex(row => row.id === source?.id) : -1;
    setTrial(undefined);
    setFailure(undefined);
    setNotice('');
    setScreen(next);
    setVisit(n => n + 1);
  }

  function refresh(reason?: string) {
    publication.current?.abort();
    setPublicationMismatch(false);
    setAction('load');
    setNotice('');
    setTrial(undefined);
    void load(source, reason);
  }

  async function run(command: Action) {
    if (locked || request.current) return;
    publication.current?.abort();
    setPublicationMismatch(false);
    const controller = new AbortController();
    request.current = controller;
    setAction(command.kind);
    setNotice('');
    setTrial(undefined);
    setFailure(undefined);
    try {
      const result = await manageConnector(command, controller.signal);
      if (controller.signal.aborted) return;
      const next = result.connector;
      const probe = command.kind === 'try' || command.kind === 'test';
      if (source && (next.id !== source.id || (probe ? next.version !== source.version : next.version <= source.version))) {
        throw new Error('EXTERNAL_VERSION_CONFLICT');
      }
      setRows(old => [next, ...old.filter(row => row.id !== next.id)]);
      if (command.kind === 'save') navigate({ page: 'detail', source: next });
      else setScreen({ page: 'detail', source: next });
      setTrial(result.trial);
      setAction(undefined);
      request.current = null;
      if (result.trial) setNotice(`${l.try} · ${t('common.total', { count: result.trial.items.length })}`);
      else if (command.kind === 'test') setNotice(l.testPassed);
      else {
        setNotice(command.kind === 'save' ? l.saved : `${t('common.success')} · ${next.name}`);
        const check = new AbortController();
        publication.current = check;
        void publishedVersions(check.signal).then(selections => {
          if (!check.signal.aborted) setPublicationMismatch(selections.has(`${next.id}:${next.version}`) !== next.enabled);
        }).catch(() => { if (!check.signal.aborted) setPublicationMismatch(true); });
      }
    } catch (error) {
      if (!controller.signal.aborted) refresh(connectorError(error));
    }
  }

  const back = () => leave(() => navigate(page === 'edit' && current && !listFailed ? { page: 'detail', source: current } : { page: 'list' }));
  const status = action ? `${action === 'try' ? l.try : action === 'test' ? l.test : ''} ${t('common.loading')}`
    : conflict && !listFailed ? l.conflict : failure ? explain(l, failure) : publicationMismatch ? `${notice} ${l.unavailable}` : notice;

  return <div className="kc-session" ref={content} tabIndex={-1}>
    {holder}
    <div className="kc-stack">
      {screen.page === 'list' ? <>
        <p>{l.intro}</p>
        <div className="kc-row">
          <Button data-start type="primary" icon={<PlusOutlined aria-hidden />} disabled={!!action || listFailed}
            onClick={() => navigate({ page: 'edit' })}>{l.add}</Button>
          <Button icon={<ReloadOutlined aria-hidden />} loading={!!action} onClick={() => refresh()}>{t('common.refresh')}</Button>
        </div>
        {!action && !listFailed && rows.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={l.empty} />}
        <div className="kc-list">
          {rows.map(row => <button type="button" key={row.id} disabled={!!action || listFailed}
            onClick={() => navigate({ page: 'detail', source: row })}>
            <ConnectorSummary source={row} /><RightOutlined aria-hidden />
          </button>)}
        </div>
      </> : <>
        <div className="kc-row">
          <Button icon={<ArrowLeftOutlined aria-hidden />} disabled={!!action} onClick={back}>{t('common.back')}</Button>
          <h2 tabIndex={-1} data-start={page === 'detail' ? true : undefined}>
            {page === 'detail' ? l.manage : source ? t('common.edit') : l.add}
          </h2>
        </div>
        {screen.page === 'edit'
          ? <ConnectorEditor source={source} locked={locked || action === 'load'} saving={action === 'save'} onDirty={setDirty}
            save={input => void run({ kind: 'save', input, source })} cancel={back} />
          : <ConnectorDetails key={visit} source={screen.source} blocked={locked} action={action} run={run}
            trial={trial} clearTrial={() => { setTrial(undefined); setNotice(''); }}
            cancel={() => refresh('EXTERNAL_CANCELLED')} edit={() => navigate({ page: 'edit', source })} />}
      </>}
    </div>
    <div className={`kc-status kc-row${failure || conflict || publicationMismatch ? ' kc-error' : ''}`}>
      {action && <Spin size="small" />}
      <span role="status" aria-atomic="true">{status}</span>
      {!action && publicationMismatch && <Button onClick={() => refresh()}>{t('common.refresh')}</Button>}
      {!action && listFailed && <Button onClick={() => refresh(conflict ? 'EXTERNAL_VERSION_CONFLICT' : undefined)}>{t('common.retry')}</Button>}
      {!action && !listFailed && conflict && <Button onClick={() =>
        navigate(current ? { page: 'detail', source: current } : { page: 'list' })}>
        {page === 'edit' ? l.discard : t('common.refresh')}
      </Button>}
    </div>
  </div>;
}

export default function ConnectorManager() {
  const l = useConnectorLabels();
  const { t } = useTranslation();
  const session = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const [openedAt, setOpenedAt] = useState<number>();
  const open = openedAt === session;
  const opener = useRef<HTMLElement | null>(null);
  const requestClose = useRef<() => void>(null);
  useEffect(() => {
    if (open) return;
    const trigger = opener.current;
    opener.current = null;
    // Escape can unmount the portal before the opening motion registers Ant's focus return.
    if (openedAt == null && trigger?.isConnected && document.activeElement === document.body) {
      trigger.focus({ preventScroll: true });
    }
  }, [open, openedAt]);

  return <>
    <Button className="kc-open" aria-haspopup="dialog" icon={<ApiOutlined aria-hidden />} onClick={event => {
      opener.current = event.currentTarget;
      setOpenedAt(session);
    }}>
      {l.title}
    </Button>
    <Drawer title={l.title} open={open} onClose={() => requestClose.current?.()} destroyOnHidden
      size="min(640px, 100vw)" rootClassName="knowledge-connectors" focusable={{ trap: true, focusTriggerAfterClose: true }}
      closable={{ 'aria-label': t('common.close'), placement: 'end' }}>
      {open && <Session ref={requestClose} close={() => setOpenedAt(undefined)} />}
    </Drawer>
  </>;
}
