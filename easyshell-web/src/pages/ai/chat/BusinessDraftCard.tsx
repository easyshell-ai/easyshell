import { lazy, Suspense, useCallback, useId, useLayoutEffect, useState } from 'react';
import { Button } from 'antd';
import { RightOutlined, WarningOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { BusinessDraft } from '../../../api/businessDrafts';
import type { VerifiedSession } from '../../../contexts/verifiedSession';
import translations from '../../../i18n/businessDrafts.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { OPS_PLANS_PATH } from '../../../router/paths';
import BusinessReceipt from './BusinessReceipt';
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
  if (editor.draft.businessId != null) return <BusinessReceipt id={editor.draft.businessId} type={editor.draft.type} actor={actor} />;
  return <Editor key={editor.revision} draft={editor.draft} actor={actor} sameOwner={sameOwner} recheck={recheck} close={close}
    replace={next => setEditor(previous => ({ draft: next, revision: previous.revision + 1 }))} />;
}

function VerifiedCard({ draft, actor, sameOwner }: CardProps) {
  const { t, i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n.resolvedLanguage || i18n.language)];
  const [closed, setClosed] = useState(false);
  const [expected, setExpected] = useState(draft);
  // A domain response retires this editor immediately. Only the authoritative draft can link to a receipt.
  const { epoch, userId } = actor;
  const load = useCallback((signal: AbortSignal) => readAfterEdits(expected, { epoch, userId }, signal),
    [expected, epoch, userId]);
  const { data, loading, reload } = useEvidenceRead(load, !closed);
  if (closed) return <div className="business-draft-actions">
    <Button onClick={() => { reload(); setClosed(false); }}>{copy.reopen}</Button>
  </div>;
  if (loading) return <span role="status">{copy.checking}</span>;
  if (!data) return <div className="chat-evidence-warning" role="status">
    <WarningOutlined aria-hidden /> {expected.businessId != null ? copy.receiptFailed : copy.unavailable}
    <Button size="small" onClick={reload}>{t('common.retry')}</Button>
  </div>;
  return <CheckedDraft draft={data} actor={actor} sameOwner={sameOwner} recheck={setExpected}
    close={saved => { setExpected(saved); setClosed(true); }} />;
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
    </div> : <VerifiedCard key={`${actor.epoch}:${actor.userId}:${draft.id}:${draft.type}:${draft.version}:${draft.businessId}`}
      draft={draft} actor={actor} sameOwner={sameOwner} />}
  </section>;
}
