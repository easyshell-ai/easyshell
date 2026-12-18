import { useCallback, useRef, useState, type Ref } from 'react';
import { Alert, Button, Input, Modal, Select, Spin, Tag, Typography, type InputRef } from 'antd';
import { SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { KnowledgeBase } from '../../api/customKnowledge';
import { retrieveKnowledge, type KnowledgeHit } from '../../api/knowledge';
import BlockDialog from './BlockDialog';
import { useDocumentLabels, useKnowledgeRequest } from './documentTools';

interface Props {
  bases: KnowledgeBase[];
  initialBase?: string;
}

function Hit({ hit, open }: { hit: KnowledgeHit; open: () => void }) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const experience = hit.source === 'experience';
  const verified = hit.experienceKind === 'repair' && hit.repairStatus === 'VERIFIED' && hit.verification === 'ORIGINAL_HOST_ONLY';
  const source = experience ? t(hit.experienceKind === 'repair' ? 'knowledge.repairExperience' : 'knowledge.sessionSummary')
    : hit.source === 'SYSTEM' ? t('knowledge.systemBase') : labels.local;
  return <div className="knowledge-block">
    <div className="knowledge-block-heading">
      <strong>{hit.headingPath?.join(' / ') || hit.title}</strong>
      {!!hit.lines?.length && <span>{labels.lines} {hit.lines.join('–')}</span>}
    </div>
    <div className="knowledge-document-context">
      <Tag>{source}</Tag>
      {experience && <Tag color={verified ? 'success' : 'default'}>{verified ? labels.verified : labels.unverified}</Tag>}
      {hit.baseName && <span>{hit.baseName}</span>}
      <span title={String(hit.revision)}>{labels.version} {String(hit.revision).slice(0, 12)}</span>
      {hit.ordinal != null && <span>#{hit.ordinal}</span>}
    </div>
    <pre>{hit.snippet ?? hit.content}</pre>
    {!!hit.matched?.length && <Typography.Text type="secondary">{labels.matched}: {hit.matched.join(' · ')}</Typography.Text>}
    <div className="knowledge-editor-bar">
      <Typography.Text type={hit.complete ? 'secondary' : 'warning'}>
        {hit.complete ? labels.complete : hit.readable === false ? labels.excerptOnly : labels.fragment}
      </Typography.Text>
      {hit.readable !== false && <Button onClick={open} aria-label={`${labels.read}: ${hit.title}`}>{labels.read}</Button>}
    </div>
  </div>;
}

function SearchForm({ bases, initialBase, input }: Props & { input: Ref<InputRef> }) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const [scope, setScope] = useState(initialBase ?? '');
  const [text, setText] = useState('');
  const [target, setTarget] = useState<KnowledgeHit>();
  const query = text.trim();
  const load = useCallback(async (signal: AbortSignal) => {
    const response = await retrieveKnowledge(query, scope || undefined, signal);
    const result = response.data;
    if (response.code !== 200 || !Array.isArray(result?.items)
      || result.items.some(item => !item?.blockRef || item.revision == null || (scope && item.baseId !== scope))) throw new Error();
    return result;
  }, [scope, query]);
  const { data, failed, pending, retry } = useKnowledgeRequest(query ? load : null, 300);
  const sources = data?.sources?.filter(item => item.coverage !== 'COMPLETE') ?? [];
  const partial = data?.coverage === 'PARTIAL' || (!!data?.items.length && sources.length > 0);
  const unavailable = failed || data?.coverage === 'UNAVAILABLE' || (!partial && data?.status === 'UNAVAILABLE');
  const noMatches = data?.coverage === 'COMPLETE' && data.status === 'NO_MATCH' && !data.items.length;
  const warning = partial ? labels.partial : unavailable || (data && !data.items.length && !noMatches) ? labels.unavailable : '';
  const groups = new Map<string, KnowledgeHit[]>();
  for (const hit of data?.items ?? []) {
    const key = hit.eventRef || hit.blockRef;
    const group = groups.get(key);
    if (group) group.push(hit);
    else groups.set(key, [hit]);
  }
  const status = noMatches && !warning ? labels.empty : [warning, groups.size ? `${labels.results}: ${groups.size}` : ''].filter(Boolean).join(' · ');

  return <>
    <div className="knowledge-fields">
      <Select aria-label={labels.scope} value={scope} onChange={setScope}
        options={[{ value: '', label: labels.all }, ...bases.map(base => ({
          value: base.id, label: `${base.name} · ${base.scope === 'SYSTEM' ? t('knowledge.systemBase') : labels.local}${base.enabled ? '' : ` · ${t('common.disabled')}`}`,
        }))]} />
      <Input ref={input} allowClear prefix={<SearchOutlined aria-hidden />} maxLength={256} aria-label={labels.query}
        placeholder={labels.query} value={text} onChange={event => setText(event.target.value)} />
    </div>
    <div role="status" aria-atomic="true" className="knowledge-sr">{status}</div>
    {!query && <Typography.Text type="secondary">{labels.searchHint}</Typography.Text>}
    {pending && <Spin />}
    {warning && <Alert role="group" type={partial ? 'warning' : 'error'} showIcon title={warning}
      description={sources.map(item => item.source === 'experience' ? t('knowledge.sectionExperience') : labels.local).join(' · ')}
      action={<Button onClick={retry}>{t('common.retry')}</Button>} />}
    {!warning && noMatches && <Typography.Paragraph>{labels.empty}</Typography.Paragraph>}
    {data && groups.size > 0 && <>
      <Typography.Text type="secondary">
        {labels.results}: {groups.size}{data.elapsedMs != null && ` · ${data.elapsedMs} ms`}
      </Typography.Text>
      {[...groups].map(([key, hits]) => <article className="knowledge-search-group" key={key}>
        {hits[0].eventRef && <strong>{hits[0].eventRef}</strong>}
        {hits.map(hit => <Hit key={hit.blockRef} hit={hit} open={() => setTarget(hit)} />)}
      </article>)}
    </>}
    <BlockDialog target={target} onClose={() => setTarget(undefined)} />
  </>;
}

export default function KnowledgeSearch(props: Props) {
  const labels = useDocumentLabels();
  const [open, setOpen] = useState(false);
  const input = useRef<InputRef>(null);
  return <>
    <Button icon={<SearchOutlined aria-hidden />} onClick={() => setOpen(true)}>{labels.search}</Button>
    <Modal open={open} title={labels.search} footer={null} centered onCancel={() => setOpen(false)}
      afterOpenChange={visible => { if (visible) input.current?.focus(); }}
      destroyOnHidden className="knowledge-document-modal knowledge-search" width="min(800px, calc(100vw - 24px))">
      {open && <SearchForm {...props} input={input} />}
    </Modal>
  </>;
}
