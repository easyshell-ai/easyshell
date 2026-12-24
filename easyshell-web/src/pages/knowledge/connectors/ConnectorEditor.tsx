import { useId, useRef, useState, type FormEvent } from 'react';
import { Button, Checkbox, Input, Radio, Typography, type InputRef } from 'antd';
import { PlusOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { requestFields, responseFields, type Connector, type ConnectorInput, type MappingField } from '../../../api/connectorManagement';
import { canRetain, initialDraft, mappingOf, validate, type Draft, type Errors } from './connectorFields';
import { useConnectorLabels } from './labels';

interface Props {
  source?: Connector;
  locked: boolean;
  saving: boolean;
  onDirty: (dirty: boolean) => void;
  save: (input: ConnectorInput) => void;
  cancel: () => void;
}

export default function ConnectorEditor({ source, locked, saving, save, cancel, onDirty }: Props) {
  const { t } = useTranslation();
  const l = useConnectorLabels();
  const prefix = useId();
  const [initial] = useState(() => initialDraft(source));
  const [draft, setDraft] = useState(initial);
  const [errors, setErrors] = useState<Errors>({});
  const [rotating, setRotating] = useState(false);
  const [secretKey, setSecretKey] = useState(0);
  const secretInput = useRef<InputRef>(null);
  const summary = useRef<HTMLDivElement>(null);
  const mapping = useRef<HTMLDetailsElement>(null);
  const nextRow = useRef(draft.constants.length);
  const dify = draft.type === 'DIFY';
  const retain = canRetain(draft, source) && !rotating;
  const names: Record<string, string> = {
    name: t('knowledge.name'), endpoint: dify ? l.difyBase : l.endpoint, datasetId: l.dataset, secret: l.secret,
    sharedDataset: l.shared, modelUse: l.model,
  };
  draft.constants.forEach(({ id }, index) => {
    names[`path-${id}`] = `${l.path} ${index + 1}`;
    names[`value-${id}`] = `${l.value} ${index + 1}`;
  });
  function update(change: Partial<Draft>) {
    const audience = 'type' in change || 'endpoint' in change || 'auth' in change || 'datasetId' in change || 'constants' in change;
    if (audience) setSecretKey(value => value + 1);
    const next = { ...draft, ...change, ...(audience && { sharedDataset: false, modelUse: false }) };
    setDraft(next);
    onDirty((!audience && !!secretInput.current?.input?.value) || JSON.stringify(next) !== JSON.stringify(initial));
    if (Object.keys(errors).length) {
      const remaining = validate(next, audience ? '' : secretInput.current?.input?.value ?? '', !rotating && canRetain(next, source));
      setErrors(Object.fromEntries(Object.entries(remaining).filter(([key]) => key in errors)));
    }
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (locked || saving) return;
    const secret = secretInput.current?.input?.value ?? '';
    const issues = validate(draft, secret, retain);
    setErrors(issues);
    if (Object.keys(issues).length) {
      if (mapping.current && Object.values(issues).some(key => key === 'invalidMapping' || key === 'constantHint')) {
        mapping.current.open = true;
      }
      requestAnimationFrame(() => summary.current?.focus());
      return;
    }
    if (secret) {
      setRotating(true);
      setSecretKey(value => value + 1);
    }
    const paths = mappingOf(draft);
    save({
      type: draft.type, name: draft.name.trim(), description: draft.description.trim(), endpoint: draft.endpoint.trim(),
      auth: draft.auth, sharedDataset: true, modelUse: true, ...(secret && draft.auth !== 'NONE' && { secret }),
      ...(dify && { datasetId: draft.datasetId.trim() }), ...(paths && { mapping: paths }),
    });
  }

  const id = (key: string) => `${prefix}-${key}`;
  const props = (key: string) => ({
    id: id(key), 'aria-invalid': !!errors[key], 'aria-describedby': errors[key] ? `${id(key)}-error` : undefined,
  });
  const issue = (key: string) => errors[key] && <span className="kc-error" id={`${id(key)}-error`}>{l[errors[key]]}</span>;
  function pathInput(key: MappingField) {
    return <div key={key}>
      <label htmlFor={id(key)}>{key}</label>
      <Input {...props(key)} placeholder={key} value={draft.paths[key]} maxLength={128} spellCheck={false}
        onChange={event => update({ paths: { ...draft.paths, [key]: event.target.value } })} />
      {issue(key)}
    </div>;
  }

  return <form onSubmit={submit} className="kc-stack" autoComplete="off" noValidate>
    {!!Object.keys(errors).length && <div ref={summary} tabIndex={-1} className="kc-summary" role="alert">
      <strong>{l.fix}</strong>
      <ul>{Object.keys(errors).map(key => <li key={key}>
        <a href={`#${id(key)}`} onClick={event => {
          event.preventDefault();
          const field = document.getElementById(id(key));
          if (mapping.current?.contains(field)) mapping.current.open = true;
          field?.focus();
        }}>{names[key] ?? key}</a>
      </li>)}</ul>
    </div>}
    <fieldset className="kc-stack" disabled={saving || locked}>
      <Radio.Group aria-label={l.provider} value={draft.type} optionType="button" buttonStyle="solid"
        options={[{ label: 'HTTP JSON', value: 'HTTP_JSON' }, { label: 'Dify Classic', value: 'DIFY' }]}
        onChange={e => update({ type: e.target.value, auth: dify ? 'NONE' : 'BEARER', datasetId: '', paths: {}, constants: [] })} />
      <div>
        <label htmlFor={id('name')}>{names.name}</label>
        <Input {...props('name')} required maxLength={80} value={draft.name} onChange={e => update({ name: e.target.value })} />
        {issue('name')}
      </div>
      <div>
        <label htmlFor={id('description')}>{t('knowledge.whenToUse')}</label>
        <Input.TextArea id={id('description')} rows={2} maxLength={500} value={draft.description}
          onChange={e => update({ description: e.target.value })} />
      </div>
      <div>
        <label htmlFor={id('endpoint')}>{names.endpoint}</label>
        <Input {...props('endpoint')} value={draft.endpoint} required maxLength={2048} spellCheck={false} inputMode="url"
          placeholder={dify ? 'https://api.dify.ai/v1' : 'https://kb.example.org/search'} onChange={e => update({ endpoint: e.target.value })} />
        {issue('endpoint') || <Typography.Text type="secondary">{dify ? l.difyHint : l.endpointHint}</Typography.Text>}
      </div>
      {dify ? <div>
        <label htmlFor={id('datasetId')}>{l.dataset}</label>
        <Input {...props('datasetId')} required maxLength={128} value={draft.datasetId} onChange={e => update({ datasetId: e.target.value })} />
        {issue('datasetId')}
      </div> : <details ref={mapping} className="kc-mapping" open={!!source?.mapping}>
        <summary>{l.mapping}</summary>
        <div className="kc-stack">
          <Typography.Text type="secondary">{l.defaults}</Typography.Text>
          <strong>{l.request}</strong>
          <div className="kc-grid">{requestFields.map(pathInput)}</div>
          <div>
            <strong>{l.constants}</strong>
            <p>{l.constantHint}</p>
          </div>
          {draft.constants.map(({ id: rowId, path, value }, index) => {
            const pathKey = `path-${rowId}`;
            const valueKey = `value-${rowId}`;
            return <div className="kc-pair" key={rowId}>
              <div>
                <label htmlFor={id(pathKey)}>{names[pathKey]}</label>
                <Input {...props(pathKey)} placeholder="filters.collection" maxLength={128} value={path} onChange={e =>
                  update({ constants: draft.constants.map(row => row.id === rowId ? { ...row, path: e.target.value } : row) })} />
                {issue(pathKey)}
              </div>
              <div>
                <label htmlFor={id(valueKey)}>{names[valueKey]}</label>
                <Input {...props(valueKey)} placeholder="ops-handbook" maxLength={64} value={value} onChange={e =>
                  update({ constants: draft.constants.map(row => row.id === rowId ? { ...row, value: e.target.value } : row) })} />
                {issue(valueKey)}
              </div>
              <Button aria-label={`${t('common.remove')} ${index + 1}`} onClick={() => {
                update({ constants: draft.constants.filter(row => row.id !== rowId) });
                requestAnimationFrame(() => document.getElementById(id('add'))?.focus());
              }}>{t('common.remove')}</Button>
            </div>;
          })}
          <div><Button id={id('add')} icon={<PlusOutlined aria-hidden />} disabled={draft.constants.length >= 8} onClick={() => {
            const key = nextRow.current++;
            update({ constants: [...draft.constants, { id: key, path: '', value: '' }] });
            requestAnimationFrame(() => document.getElementById(id(`path-${key}`))?.focus());
          }}>{l.addConstant}</Button></div>
          <div>
            <strong>{l.response}</strong>
            <p>{l.responseHint}</p>
          </div>
          <div className="kc-grid">{responseFields.map(pathInput)}</div>
        </div>
      </details>}
      <div className="kc-stack">
        <strong>{l.auth}</strong>
        {dify ? <span>Bearer · Dify API Key</span> : <Radio.Group aria-label={l.auth} value={draft.auth}
          options={[{ value: 'NONE', label: l.none }, { value: 'BEARER', label: 'Bearer' }, { value: 'API_KEY', label: 'X-API-Key' }]}
          onChange={e => update({ auth: e.target.value })} />}
        {draft.auth !== 'NONE' && <div>
          <label htmlFor={id('secret')}>{l.secret}</label>
          <Input key={secretKey} ref={secretInput} {...props('secret')} type="password" autoComplete="new-password"
            required={!retain} spellCheck={false} onChange={() => update({})} />
          {issue('secret') || <Typography.Text type="secondary">{retain ? l.retain : source ? l.rebind : l.keyHint}</Typography.Text>}
        </div>}
      </div>
      <div className="kc-stack kc-consent">
        {(['sharedDataset', 'modelUse'] as const).map(key => <div key={key}>
          <Checkbox {...props(key)} checked={draft[key]} onChange={e => update({ [key]: e.target.checked })}>{names[key]}</Checkbox>
          {issue(key)}
        </div>)}
      </div>
      <Typography.Text type="secondary">{l.saveHint}</Typography.Text>
    </fieldset>
    <div className="kc-row kc-actions">
      <Button onClick={cancel} disabled={saving || locked}>{t('common.cancel')}</Button>
      <Button type="primary" htmlType="submit" disabled={locked} loading={saving}>{t('common.save')}</Button>
    </div>
  </form>;
}
