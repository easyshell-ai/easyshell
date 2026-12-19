import { lazy, Suspense, useCallback, useId, useLayoutEffect, useRef, useState } from 'react';
import { Button } from 'antd';
import { RightOutlined, WarningOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { cancelBusinessDraft, type BusinessDraft } from '../../../api/businessDrafts';
import { getSessionEpoch } from '../../../api/request';
import { readFailure } from '../../../api/readFailure';
import type { VerifiedSession } from '../../../contexts/verifiedSession';
import translations from '../../../i18n/businessDrafts.json';
import cardReads from '../../../i18n/chatCardReads.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { OPS_PLANS_PATH } from '../../../router/paths';
import BusinessReceipt, { CancelledReceipt } from './BusinessReceipt';
import { draftEdits, readAfterEdits, type EditState } from './draftEdits';
import { useEvidenceRead } from './evidenceSource';
import './business-draft.css';

const OpsPlanCardForm = lazy(() => import('../OpsPlanEditor').then(module => ({ default: module.OpsPlanCardForm })));
const ScanCardForm = lazy(() => import('../../security/ScanLaunchDialog').then(module => ({ default: module.ScanCardForm })));

type CardProps = { draft: BusinessDraft; actor: VerifiedSession; sameOwner: () => boolean };
type EditorProps = CardProps & { recheck: (draft: BusinessDraft) => void; close: (draft: BusinessDraft) => void };

function Editor({ draft, actor, sameOwner, replace, recheck, close }: EditorProps & {
  replace: (draft: BusinessDraft) => void;
}) {
  const { t, i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n.resolvedLanguage || i18n.language)];
  const [state, setState] = useState<EditState>('draft');
  const [current, setCurrent] = useState(draft);
  const [edits] = useState(() => draftEdits(draft, actor, sameOwner, (next, saved) => {
    setState(next);
    if (saved) setCurrent(saved);
    else if (next === 'conflict' || next === 'targetsChanged') {
      setCurrent(previous => previous.targetSource ? { ...previous, targetSource: undefined } : previous);
    }
  }, replace, recheck, close));
  useLayoutEffect(() => edits.attach(), [edits]);
  const Form = draft.type === 'OPS_PLAN' ? OpsPlanCardForm : ScanCardForm;
  const selectionError = state === 'targetLimit' || state === 'targetsChanged';
  const warning = selectionError || state === 'failed' || state === 'conflict' || state === 'checkFailed';
  return <>
    <div className={warning ? 'chat-evidence-warning' : 'chat-evidence-meta'} role="status" aria-atomic="true">
      {warning && <WarningOutlined aria-hidden />} {selectionError
        ? t(state === 'targetLimit' ? 'opsPlanForm.limit' : 'opsPlanForm.staleTargets')
        : state !== 'verified' && copy[state]}
      {state === 'failed' && <Button size="small" onClick={() => void edits.flush()}>{t('common.retry')}</Button>}
      {state === 'conflict' && <Button size="small" onClick={() => void edits.reload()}>{copy.reload}</Button>}
    </div>
    <Suspense fallback={<span role="status">{t('common.loading')}</span>}>
      <Form draft={current} onEdit={edits.onEdit} beforeSubmit={edits.beforeSubmit} onAccepted={edits.onAccepted}
        onConflict={edits.onConflict} onCancel={edits.onCancel} />
    </Suspense>
  </>;
}

function CheckedDraft({ draft, actor, sameOwner, recheck, close }: EditorProps) {
  const [editor, setEditor] = useState({ draft, revision: 0 });
  if (editor.draft.cancelled) return <CancelledReceipt draftId={editor.draft.id} actor={actor}
    refresh={() => recheck(editor.draft)} />;
  if (editor.draft.businessId != null) return <BusinessReceipt id={editor.draft.businessId}
    draftId={editor.draft.id} type={editor.draft.type} actor={actor} />;
  return <Editor key={editor.revision} draft={editor.draft} actor={actor} sameOwner={sameOwner} recheck={recheck} close={close}
    replace={next => setEditor(previous => ({ draft: next, revision: previous.revision + 1 }))} />;
}

function ClosedDraft({ draft, actor, sameOwner, reopen }: CardProps & { reopen: (expected: BusinessDraft) => void }) {
  const { t, i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n.resolvedLanguage || i18n.language)];
  const [busy, setBusy] = useState(false);
  const [cancelled, setCancelled] = useState<BusinessDraft>();
  const pending = useRef<AbortController | null>(null);
  useLayoutEffect(() => () => pending.current?.abort(), []);

  const discard = async () => {
    const owner = () => getSessionEpoch() === actor.epoch && sameOwner();
    if (pending.current || !owner()) return;
    const controller = new AbortController();
    pending.current = controller;
    setBusy(true);
    const current = () => !controller.signal.aborted && owner();
    try {
      const verified = await readAfterEdits(draft, actor, controller.signal);
      if (!current()) return;
      if (verified.cancelled) return setCancelled(verified);
      if (verified.businessId != null || verified.version !== draft.version) return reopen(verified);
      const result = await cancelBusinessDraft(verified, controller.signal);
      if (current()) setCancelled(result);
    } catch {
      // Resolve lost responses and concurrent decisions by reading only. Never repeat the POST.
      if (current()) reopen(draft);
    }
  };
  if (cancelled) return <CancelledReceipt draftId={cancelled.id} actor={actor} refresh={() => reopen(cancelled)} />;
  return <div className="business-draft-actions">
    <Button disabled={busy} onClick={() => reopen(draft)}>{copy.reopen}</Button>
    <Button danger loading={busy} onClick={() => void discard()}>{copy.discard}</Button>
    {busy && <span role="status">{t('common.loading')}</span>}
  </div>;
}

function VerifiedCard({ draft, actor, sameOwner }: CardProps) {
  const { t, i18n } = useTranslation();
  const locale = normalizeLanguage(i18n.resolvedLanguage || i18n.language);
  const copy = translations[locale];
  const [closed, setClosed] = useState(false);
  const [expected, setExpected] = useState(draft);
  const confirmed = useRef<HTMLDivElement>(null);
  // A domain response retires this editor immediately. Only the authoritative draft can link to a receipt.
  const { epoch, userId } = actor;
  const load = useCallback((signal: AbortSignal) => readAfterEdits(expected, { epoch, userId }, signal),
    [expected, epoch, userId]);
  const { data, loading, cause, reload } = useEvidenceRead(load, !closed);
  const handoff = draft.type === 'OPS_PLAN' && draft.businessId == null && expected.businessId != null
    && data?.businessId === expected.businessId && !loading;
  useLayoutEffect(() => {
    if (!handoff) return;
    // A tall editor collapses above the viewport when another draft follows it.
    let frame = requestAnimationFrame(() => {
      // Let the history window restore its row anchor after measuring the collapsed editor.
      frame = requestAnimationFrame(() => confirmed.current?.scrollIntoView?.({ block: 'center' }));
    });
    return () => cancelAnimationFrame(frame);
  }, [handoff]);
  if (closed) return <ClosedDraft draft={expected} actor={actor} sameOwner={sameOwner}
    reopen={next => { setExpected(next); reload(); setClosed(false); }} />;
  if (loading) return <span role="status">{copy.checking}</span>;
  if (!data) {
    const failure = readFailure(cause);
    const unavailable = expected.businessId != null || expected.cancelled ? copy.receiptFailed : copy.unavailable;
    return <div className="chat-evidence-warning" role="status">
      <WarningOutlined aria-hidden /> {failure === 'denied' ? cardReads[locale].draftDenied
        : failure === 'missing' ? cardReads[locale].draftMissing : unavailable}
      {(failure === 'temporary' || failure === 'invalid') && <Button size="small" onClick={reload}>{t('common.retry')}</Button>}
    </div>;
  }
  const card = <CheckedDraft draft={data} actor={actor} sameOwner={sameOwner} recheck={next => { setExpected(next); reload(); }}
    close={saved => { setExpected(saved); setClosed(true); }} />;
  return handoff ? <div ref={confirmed}>{card}</div> : card;
}

export default function BusinessDraftCard({ draft, actor, sameOwner, onInteract }: CardProps & { onInteract?: () => void }) {
  const { t, i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n.resolvedLanguage || i18n.language)];
  const title = useId();
  return <section className="business-draft chat-evidence-card" aria-labelledby={title}
    onFocusCapture={onInteract} onContextMenu={event => event.stopPropagation()}>
    <h3 id={title}>{draft.type === 'SECURITY_SCAN' ? copy.scan : t('aiOps.plan')}</h3>
    {draft.type === 'MANUAL_PLAN' ? <div className="business-draft-actions">
      <a href={`${OPS_PLANS_PATH}?create=manual`}>{copy.manual}<RightOutlined aria-hidden /></a>
    </div> : <VerifiedCard key={`${actor.epoch}:${actor.userId}:${draft.id}:${draft.type}:${draft.version}:${draft.businessId}:${draft.cancelled}`}
      draft={draft} actor={actor} sameOwner={sameOwner} />}
  </section>;
}
