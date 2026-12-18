import { useCallback, useState, useSyncExternalStore } from 'react';
import { LeftOutlined, RightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getChatRequestDetails, type ChatRequestDetail, type RequestAttempt } from '../../../api/chatRequestDetails';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { normalizeLanguage, type SupportedLanguage } from '../../../i18n/localeResources';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { useEvidenceRead } from './evidenceSource';
import translations from './requestDetails.json';
import '../../../components/common/detail-drawer.css';
import './request-details.css';

type Props = { sessionId: string; messageId: number };
type Copy = typeof translations['en-US'];
const copy: Record<SupportedLanguage, Copy> = translations;
type ContentProps = { data: ChatRequestDetail; labels: Copy };

function PlainText({ text }: { text: string }) {
  return <pre className="es-detail-code" tabIndex={0} dir="auto">{maskChatSecrets(text)}</pre>;
}

function Usage({ data: { reported, estimate }, labels }: ContentProps) {
  return <div className="request-usage">
    <section>
      <h4>{labels.reported}</h4>
      {reported ? <dl>
        <div><dt>{labels.input}</dt><dd>{reported.input}</dd></div>
        <div><dt>{labels.output}</dt><dd>{reported.output}</dd></div>
      </dl> : <span>{labels.missing}</span>}
    </section>
    <section>
      <h4>{labels.estimate}</h4>
      {estimate ? <>
        <dl>
          <div><dt>{labels.input}</dt><dd>{estimate.messages + estimate.definitions + estimate.media}</dd></div>
          <div><dt>{labels.reserve}</dt><dd>{estimate.output}</dd></div>
          <div><dt>{labels.window}</dt><dd>{estimate.window}</dd></div>
        </dl>
        <details>
          <summary>{labels.input}</summary>
          <dl>
            <div><dt>{labels.messages}</dt><dd>{estimate.messages}</dd></div>
            <div><dt>{labels.tools}</dt><dd>{estimate.definitions}</dd></div>
            <div><dt>{labels.media}</dt><dd>{estimate.media}</dd></div>
          </dl>
        </details>
      </> : <span>{labels.missing}</span>}
    </section>
  </div>;
}

function Inputs({ data, labels }: ContentProps) {
  return <section className="es-detail-section">
    <h4>{labels.inputs}</h4>
    {data.inputs.length === 0 && <span>{labels.missing}</span>}
    {data.inputs.map(({ kind, status, text }, index) => {
      const included = status === 'INCLUDED' && (kind === 'MESSAGE' || kind === 'CONFIGURATION_OBJECTIVE');
      const hidden = status === 'WITHHELD' ? labels.WITHHELD : labels.UNAVAILABLE;
      const known = ['MESSAGE', 'CONFIGURATION_OBJECTIVE', 'ATTACHMENT', 'REPORT', 'SKILL', 'CHECKPOINT', 'DELEGATION'].includes(kind);
      return <div key={index}>
        {known && <span>{labels[kind]}</span>}
        {included && text ? <PlainText text={text} /> : <span className="request-muted">{known && ' · '}{hidden}</span>}
      </div>;
    })}
  </section>;
}

function Definitions({ data, labels }: ContentProps) {
  return <>
    <section className="es-detail-section">
      <h4>{labels.instructions}</h4>
      {data.instructions.map(({ sources, content }, index) => <div key={index}>
        <details>
          <summary>{labels.sources} ({sources.length}){sources.some(s => s.visibility === 'WITHHELD') && ` · ${labels.WITHHELD}`}</summary>
          <ol>{sources.map((s, i) => <li key={i}>
            <bdi>{maskChatSecrets(s.module)} / {maskChatSecrets(s.id)}</bdi>{s.version != null && ` · v${s.version}`}
            {s.visibility === 'WITHHELD' && ` · ${labels.WITHHELD}`}
            <code>SHA-256: {s.sha256}</code>
          </li>)}</ol>
        </details>
        {sources.some(s => s.visibility === 'INCLUDED') && <PlainText text={content} />}
      </div>)}
      {data.retryInstruction && <><h4>{labels.retryInstruction}</h4><PlainText text={data.retryInstruction} /></>}
    </section>
    <section className="es-detail-section">
      <h4>{labels.tools} ({data.tools.length})</h4>
      <div className="es-detail-meta">
        {data.bindingRevision != null && <span>{labels.revision} {data.bindingRevision}</span>}
        <span>{labels.bytes}: {data.schemaBytes}</span>
      </div>
      <code>SHA-256: {data.offerDigest}</code>
      {data.tools.map((tool, index) => <details key={index}>
        <summary><bdi>{maskChatSecrets(tool.name)}</bdi> · v{tool.contractVersion}
          {tool.visibility === 'WITHHELD' && ` · ${labels.WITHHELD}`}</summary>
        <code>SHA-256: {tool.sha256}</code>
        {tool.visibility === 'INCLUDED' && <>
          {tool.description && <PlainText text={tool.description} />}
          {tool.inputSchema && <><h4>{labels.schema}</h4><PlainText text={tool.inputSchema} /></>}
        </>}
      </details>)}
    </section>
  </>;
}

function Reader({ sessionId, messageId, labels }: Props & { labels: Copy }) {
  const { t } = useTranslation();
  const [{ step, attempt }, select] = useState<{ step: number; attempt?: RequestAttempt }>({ step: 0 });
  const load = useCallback((signal: AbortSignal) => getChatRequestDetails(sessionId, messageId, step, signal, attempt),
    [sessionId, messageId, step, attempt]);
  const { data, loading, reload } = useEvidenceRead(load);
  const move = (target: number) => {
    if (!data || target < 0 || target >= data.total) return;
    const { turnId, runId, attemptNo, total } = data;
    select({ step: target, attempt: { turnId, runId, attemptNo, total } });
  };
  return <section className="request-details es-detail-panel" aria-label={labels.title}>
    <div className="es-detail-section-bar">
      <h3 className="es-detail-section-title">{labels.title}</h3>
      <div className="request-steps">
        <button type="button" aria-label={labels.previous} title={labels.previous} disabled={!data || step === 0}
          onClick={() => move(step - 1)}><LeftOutlined aria-hidden /></button>
        <span aria-live="polite">{labels.step} {step}</span>
        <button type="button" aria-label={labels.next} title={labels.next} disabled={!data || step + 1 >= data.total}
          onClick={() => move(step + 1)}><RightOutlined aria-hidden /></button>
      </div>
    </div>
    {loading ? <span role="status">{t('common.loading')}</span> : !data ? <div className="es-detail-section-bar">
      <span role="status">{labels.unavailable}</span>
      <button type="button" onClick={reload}>{t('common.retry')}</button>
    </div> : <>
      <div className="es-detail-section-bar">
        <strong><bdi>{maskChatSecrets([data.provider, data.model].filter(Boolean).join(' / ')) || labels.missing}</bdi></strong>
        <span className="request-delivery" data-delivery={data.delivery}>{labels[data.delivery]}</span>
      </div>
      <div className="es-detail-meta">
        <span>{labels.mode}: {data.mode}</span><span>{labels.total}: {data.total}</span>
        <span>{labels.attempt} {data.attemptNo}</span><span>{labels.iteration} {data.iteration}</span>
        <span>{labels.retry} {data.retry}</span>{data.compacted && <span>{labels.compacted}</span>}
      </div>
      <Usage data={data} labels={labels} />
      <Inputs data={data} labels={labels} />
      <Definitions data={data} labels={labels} />
      <details>
        <summary>{labels.trace}</summary>
        <code>turnId: {maskChatSecrets(data.turnId)}</code>
        <code>runId: {maskChatSecrets(data.runId)}</code>
        <code>messageId: {messageId}</code>
      </details>
    </>}
  </section>;
}

export default function RequestDetails(props: Props) {
  const { i18n } = useTranslation();
  const labels = copy[normalizeLanguage(i18n.language)];
  const [opened] = useState(getSessionEpoch);
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  // A different account must open the drawer itself, even for the same message.
  if (epoch !== opened) return <span role="status">{labels.unavailable}</span>;
  return <Reader key={`${props.sessionId}:${props.messageId}`} {...props} labels={labels} />;
}
