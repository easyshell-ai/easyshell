import { useEffect, useId, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Input } from 'antd';
import { ArrowRightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getChatRun, isChatRunFinalized, type RecoverableChatRun } from '../../../api/ai';
import { checkIncidentReview, matchesSubmissionTarget, submitIncidentReview, type ReviewModel } from '../../../api/chatEvidence';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { useEvidenceLabels } from '../../../i18n/chatEvidence';
import { chatSessionPath } from '../../../router/paths';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { newIdempotencyKey } from '../../../utils/idempotencyKey';
import MarkdownContent from '../../../components/MarkdownContent';
import EvidenceCards from './EvidenceCards';

export interface ReviewOptions {
  model?: ReviewModel;
  onSettled?: (sessionId: string) => void;
}

type Turn = { key: string; question: string; run: RecoverableChatRun };

/** Observe only the admitted review run. Closing a drawer detaches the reader, never stops a task. */
export default function IncidentReview({ incidentRef, sessionId, model = {}, onSettled }: ReviewOptions & {
  incidentRef: string;
  sessionId?: string;
}) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  const inputId = useId();
  const [draft, setDraft] = useState('');
  const [separate, setSeparate] = useState(false);
  const [turns, setTurns] = useState<Turn[]>([]);
  const [posting, setPosting] = useState(false);
  const [rejected, setRejected] = useState(false);
  const [uncertain, setUncertain] = useState<{ key: string; target?: string }>();
  const [readError, setReadError] = useState(false);
  const request = useRef<AbortController | null>(null);
  const settled = useRef<string | null>(null);
  const latest = turns.at(-1);
  const pending = latest && !isChatRunFinalized(latest.run);
  const submitLabel = t(uncertain ? 'workspace.submission.check' : 'aiOps.inquirySubmit');

  useEffect(() => {
    const unsubscribe = subscribeSessionEpoch(() => request.current?.abort());
    return () => { unsubscribe(); request.current?.abort(); };
  }, []);

  useEffect(() => {
    if (!latest || readError) return;
    const { sessionId: actual, runId } = latest.run;
    if (!pending) {
      if (settled.current !== runId) {
        settled.current = runId;
        onSettled?.(actual);
      }
      return;
    }
    const epoch = getSessionEpoch();
    const controller = new AbortController();
    const current = () => !controller.signal.aborted && getSessionEpoch() === epoch;
    const refresh = async () => {
      try {
        const result = await getChatRun(runId, controller.signal);
        if (!current()) return;
        if (result.code !== 200 || result.data?.runId !== runId || result.data.sessionId !== actual) {
          setReadError(true);
          return;
        }
        setTurns(previous => previous.map(turn => turn === latest ? { ...turn, run: result.data } : turn));
      } catch {
        if (current()) setReadError(true);
      }
    };
    const timer = window.setTimeout(refresh, 1500);
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [latest, pending, readError, onSettled]);

  const ask = async () => {
    const question = draft.trim();
    if (request.current || pending || !question || (model.enableTools === false && !uncertain)) return;
    const controller = new AbortController();
    const key = uncertain?.key ?? newIdempotencyKey();
    // Admission decides whether the requested session is busy and needs an isolated root.
    const target = uncertain ? uncertain.target : latest?.run.sessionId ?? (separate ? undefined : sessionId);
    const epoch = getSessionEpoch();
    const current = () => !controller.signal.aborted && epoch === getSessionEpoch();
    request.current = controller;
    setPosting(true);
    setRejected(false);
    try {
      const response = uncertain
        ? await checkIncidentReview(key, controller.signal)
        : await submitIncidentReview(key, incidentRef, target, question, model, controller.signal);
      if (!current()) return;
      const receipt = response.data;
      const run = receipt?.run;
      const associated = response.code === 200 && receipt?.status === 'ASSOCIATED'
        && matchesSubmissionTarget(target, receipt, incidentRef);
      if (associated && !receipt.sessionUnavailable
        && run?.sessionId && run.runId && run.sessionId === receipt.sessionId && run.runId === receipt.runId) {
        setTurns(previous => [...previous, { key, question, run }]);
        setDraft('');
        setUncertain(undefined);
      } else if ((response.code === 200 && (receipt?.status === 'ABANDONED' || receipt?.status === 'RETIRED'))
        || (associated && receipt.sessionUnavailable && run == null)
        || (!uncertain && (response.code === 400 || response.errorCode === 'CHAT_ADMISSION_REJECTED'))) {
        setRejected(true);
        setUncertain(undefined);
      } else {
        setUncertain({ key, target });
      }
    } catch {
      if (current()) setUncertain({ key, target });
    } finally {
      if (current()) setPosting(false);
      request.current = null;
    }
  };

  return <section className="es-detail-section chat-review" aria-label={labels.review}>
    <h3 className="es-detail-section-title">{labels.review}</h3>
    <span className="chat-evidence-meta">{labels.hint}</span>
    {!latest && !sessionId && <span className="chat-evidence-meta">{labels.separateHint}</span>}
    {turns.map(({ key, question, run }) => <article key={key} className="es-detail-panel">
      <strong>{maskChatSecrets(question)}</strong>
      {run.content && <MarkdownContent content={maskChatSecrets(run.content)} hideImages />}
      {run.contentTruncated && <span>{labels.excerpt}</span>}
      {isChatRunFinalized(run) && <>
        {(run.status !== 'COMPLETED' || !run.content) && <Alert type="warning" showIcon title={t('aiOps.inquiryFailed')} />}
        <EvidenceCards sessionId={run.sessionId} runId={run.runId} readOnly latest={run.runId === latest?.run.runId} />
      </>}
    </article>)}
    {latest && <div className="es-detail-actions">
      <span role="status">{pending ? !readError && t('ai.chat.thinking') : latest.run.status === 'COMPLETED' && latest.run.content ? labels.ready : ''}</span>
      <a className="es-detail-action" href={chatSessionPath(latest.run.sessionId)}>
        {labels.open}<ArrowRightOutlined aria-hidden />
      </a>
    </div>}
    {readError && <Alert type="warning" showIcon title={t('workspace.streamInterrupted')}
      action={<Button onClick={() => setReadError(false)}>{t('common.retry')}</Button>} />}
    <form className="es-detail-section" onSubmit={event => { event.preventDefault(); void ask(); }}>
      <label htmlFor={inputId}>{t('aiOps.inquiryQuestion')}</label>
      <Input.TextArea id={inputId} value={draft} rows={3} maxLength={2000} readOnly={posting || !!uncertain}
        onChange={event => setDraft(event.target.value)} />
      {rejected && <Alert type="error" showIcon title={t('aiOps.inquiryFailed')} />}
      {uncertain && <Alert type="warning" showIcon title={t('workspace.submission.unresolved')} />}
      {!uncertain && model.enableTools === false && <Alert type="info" showIcon title={labels.toolsOff} />}
      <div className="es-detail-actions">
        <Button type="primary" htmlType="submit" loading={posting} aria-busy={posting}
          aria-label={submitLabel}
          disabled={!draft.trim() || !!pending || (!uncertain && model.enableTools === false)}>
          {submitLabel}
        </Button>
        {!latest && sessionId && <Checkbox disabled={posting || !!uncertain} checked={separate}
          onChange={event => setSeparate(event.target.checked)}>{labels.separate}</Checkbox>}
      </div>
    </form>
  </section>;
}
