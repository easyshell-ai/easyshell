import { useEffect, useId, useState } from 'react';
import { Button, Input, Select, Tag, Typography } from 'antd';
import { EditOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { Action, Connector, Trial } from '../../../api/connectorManagement';
import { useDocumentLabels } from '../documentTools';
import ConnectorSummary from './ConnectorSummary';
import { useConnectorLabels } from './labels';
import vocabulary from './connectorTerms.json';

// ExternalQuery.GENERIC and CODES, excluding standalone "check" (ignored without "health").
const options = vocabulary.map(value => ({ value, label: value }));

interface Props {
  source: Connector;
  blocked: boolean;
  action?: Action['kind'] | 'load';
  run: (action: Action) => void;
  edit: () => void;
  trial?: Trial;
  clearTrial: () => void;
  cancel: () => void;
}

function Automatic({ source, blocked, run, action }: Props) {
  const l = useConnectorLabels();
  const id = useId();
  const [terms, setTerms] = useState(source.terms);
  const unchanged = source.automatic && terms.length === source.terms.length && terms.every(term => source.terms.includes(term));
  return <section className="kc-stack">
    <h3>{l.automatic}</h3>
    <p>{l.autoHint}</p>
    <div>
      <label htmlFor={id}>{l.terms} · {terms.length}/16</label>
      <Select<string[]> id={id} mode="multiple" showSearch maxCount={16} value={terms} options={options} virtual={false}
        disabled={blocked || !!action} placeholder={l.terms} aria-describedby={`${id}-hint`}
        onChange={setTerms} getPopupContainer={node => node.parentElement!} />
      <Typography.Text id={`${id}-hint`} type="secondary">{l.termHint}</Typography.Text>
    </div>
    <div className="kc-row">
      <Button disabled={blocked || !!action || !terms.length || unchanged || terms.some(term => !vocabulary.includes(term))}
        onClick={() => run({ kind: 'automatic', source, automatic: true, terms })}>
        {source.automatic ? l.updateTerms : l.optIn}
      </Button>
      {source.automatic && <Button disabled={blocked || !!action}
        onClick={() => run({ kind: 'automatic', source, automatic: false, terms: [] })}>{l.optOut}</Button>}
    </div>
  </section>;
}

export default function ConnectorDetails(props: Props) {
  const { source, run, action, blocked, trial, clearTrial, edit, cancel } = props;
  const { t } = useTranslation();
  const l = useConnectorLabels();
  const doc = useDocumentLabels();
  const id = useId();
  const [query, setQuery] = useState('');
  const [now, setNow] = useState(() => Date.now());
  const expires = Date.parse(source.lastTrialAt ?? '') + 30 * 60_000;
  const ready = source.trialPassed && expires > now;
  useEffect(() => {
    if (!ready || source.enabled) return;
    const timer = window.setTimeout(() => setNow(expires), Math.max(0, expires - Date.now()));
    return () => window.clearTimeout(timer);
  }, [ready, source.enabled, expires]);
  const probing = action === 'try' || action === 'test';
  const disabled = !!action || blocked;
  return <>
    <section className="kc-stack">
      <ConnectorSummary source={source} />
      <div className="kc-meta">
        <bdi>{source.endpoint}</bdi>
        {source.datasetId && <span>{l.dataset}: <bdi>{source.datasetId}</bdi></span>}
        <span>{l.auth}: {source.auth === 'NONE' ? l.none : <>
          {source.auth === 'BEARER' ? 'Bearer' : 'X-API-Key'} · {source.secretConfigured ? l.configured : l.rebind}
        </>}</span>
      </div>
      <div className="kc-row">
        <Button icon={<EditOutlined aria-hidden />} disabled={disabled} onClick={edit}>
          {source.auth === 'NONE' ? t('common.edit') : l.rotate}
        </Button>
        <Button loading={action === 'test'} disabled={disabled && action !== 'test'} onClick={() => run({ kind: 'test', source })}>{l.test}</Button>
      </div>
    </section>
    <section className="kc-stack">
      <h3>{l.try}</h3>
      <form className="kc-stack" onSubmit={event => {
        event.preventDefault();
        if (!disabled && query.trim()) run({ kind: 'try', source, query: query.trim() });
      }}>
        <div>
          <label htmlFor={id}>{l.query}</label>
          <Input id={id} value={query} maxLength={250} autoComplete="off" aria-describedby={`${id}-hint`}
            readOnly={disabled} onChange={e => { setQuery(e.target.value); clearTrial(); }} />
          <Typography.Text id={`${id}-hint`} type="secondary">{l.queryHint}</Typography.Text>
        </div>
        <div className="kc-row">
          <Button htmlType="submit" type="primary" icon={<SearchOutlined aria-hidden />} loading={action === 'try'}
            disabled={!query.trim() || (disabled && action !== 'try')}>{l.try}</Button>
          {probing && <Button onClick={cancel}>{t('common.cancel')}</Button>}
        </div>
      </form>
      {trial && <div className="kc-preview" role="region" aria-label={t('knowledge.preview')} tabIndex={0}>
        <strong>{t('knowledge.preview')} · {trial.items.length}</strong>
        {trial.items.length === 0 && <p>{l.emptyTrial}</p>}
        {trial.items.map((item, i) => <article key={i}>
          <div className="kc-row"><strong><bdi>{item.title}</bdi></strong>
            <Tag>{item.complete ? doc.complete : doc.fragment}</Tag></div>
          <p dir="auto">{item.snippet}</p>
        </article>)}
        {trial.truncated && <p>{l.truncated}</p>}
      </div>}
    </section>
    <section className="kc-stack">
      <h3>{l.access}</h3>
      <p>{source.enabled ? l.disableHint : ready ? l.enableHint : l.trialRequired}</p>
      <div>
        <Button type={source.enabled || !ready ? 'default' : 'primary'} danger={source.enabled}
          loading={action === 'enable' || action === 'disable'}
          disabled={(disabled && action !== 'enable' && action !== 'disable') || (!source.enabled && !ready)}
          onClick={() => {
            if (!source.enabled && Date.now() >= expires) setNow(expires);
            else run({ kind: source.enabled ? 'disable' : 'enable', source });
          }}>
          {t(source.enabled ? 'knowledge.disable' : 'knowledge.enable')}
        </Button>
      </div>
    </section>
    {source.enabled && <Automatic key={source.version} {...props} />}
  </>;
}
