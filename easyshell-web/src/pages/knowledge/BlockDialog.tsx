import { useCallback, useRef, useState } from 'react';
import { Alert, Button, Modal, Spin, Typography } from 'antd';
import { LeftOutlined, RightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getKnowledgeEntry } from '../../api/customKnowledge';
import { readKnowledgeBlock, type BlockDirection, type KnowledgeHit } from '../../api/knowledge';
import ExperienceDetails from './ExperienceDetails';
import { useDocumentLabels, useKnowledgeRequest } from './documentTools';

interface BlockTarget {
  blockRef: string;
  revision?: string | number;
  baseId?: string;
  documentId?: string;
  source?: string;
}

interface Step {
  from: BlockTarget;
  direction: BlockDirection;
  cursor?: string;
  prefix?: string;
}

type ReadResult =
  | { block: KnowledgeHit; error?: never }
  | { error: 'stale' | 'unavailable'; block?: never; baseId?: string; documentId?: string };

function Latest({ baseId, entryId, onClose }: { baseId: string; entryId: string; onClose: () => void }) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const load = useCallback(async (signal: AbortSignal) => {
    const result = await getKnowledgeEntry(baseId, entryId, signal);
    if (result.code !== 200 || result.data?.id !== entryId || result.data.knowledgeBaseId !== baseId) throw new Error();
    return result.data;
  }, [baseId, entryId]);
  const { pending, data, failed, retry } = useKnowledgeRequest(load);
  return <>
    <Button onClick={onClose}>{t('common.back')}</Button>
    {pending && <Spin />}
    {failed && <Alert title={labels.unavailable} type="error" showIcon action={<Button onClick={retry}>{t('common.retry')}</Button>} />}
    {data && <>
      <h3>{data.title} · {labels.latest} · {labels.version} {data.version}</h3>
      <pre tabIndex={0} className="knowledge-review-body">{data.content}</pre>
    </>}
  </>;
}

async function read(step: Step, signal: AbortSignal): Promise<ReadResult> {
  const { from, direction, cursor, prefix = '' } = step;
  if (!from.blockRef || /^\.{1,2}$/.test(from.blockRef)) return { error: 'unavailable' };
  const response = await readKnowledgeBlock(from.blockRef, { direction, cursor, baseId: from.baseId }, signal);
  const block = response.data;
  const unavailable = { error: 'unavailable' as const };
  if (response.code === 410) return { error: 'stale', baseId: from.baseId, documentId: from.documentId };
  if (response.code !== 200 || !block) return unavailable;
  if ((from.baseId && from.baseId !== block.baseId) || (from.documentId && from.documentId !== block.documentId)) {
    if (!('blockRef' in block)) return unavailable;
    return { error: 'stale' };
  }
  if (!('blockRef' in block)) {
    return ['VERSION_UNAVAILABLE', 'KNOWLEDGE_VERSION_UNAVAILABLE'].includes(block.reason ?? '')
      ? { error: 'stale', baseId: block.baseId, documentId: block.documentId } : unavailable;
  }
  if (block.status === 'UNAVAILABLE') return unavailable;
  if ((direction === 'CURRENT' && block.blockRef !== from.blockRef)
    || (direction !== 'CURRENT' && (!from.documentId || block.blockRef === from.blockRef))
    || (from.source && from.source !== block.source)
    || (from.revision != null && String(block.revision) !== String(from.revision))) {
    return { error: 'stale', baseId: from.baseId, documentId: from.documentId };
  }
  if (typeof block.content !== 'string' || typeof block.complete !== 'boolean'
    || (block.offset != null && block.offset !== prefix.length)
    || (cursor && cursor === block.nextCursor)) return unavailable;
  return { block: { ...block, content: prefix + block.content } };
}

function Reader({ target }: { target: BlockTarget }) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const [step, setStep] = useState<Step>({ from: target, direction: 'CURRENT' });
  const [latest, setLatest] = useState(false);
  const body = useRef<HTMLPreElement>(null);
  const load = useCallback((signal: AbortSignal) => read(step, signal), [step]);
  const { data, failed, pending, retry } = useKnowledgeRequest(load);
  const block = data?.block;
  const stale = data?.error === 'stale';
  const latestBase = stale && data.baseId;
  const latestEntry = stale && data.documentId;
  const more = block && (!block.complete || !!block.nextCursor);
  const move = (from: KnowledgeHit, direction: BlockDirection) => {
    body.current?.focus({ preventScroll: true });
    if (direction === 'CURRENT' && from.nextCursor) {
      setStep({ from, direction, prefix: from.content, cursor: from.nextCursor });
    } else {
      if (body.current) body.current.scrollTop = 0;
      setStep({ from, direction });
    }
  };
  if (latest && latestBase && latestEntry) {
    return <Latest baseId={latestBase} entryId={latestEntry} onClose={() => setLatest(false)} />;
  }
  return <>
    {pending && <Spin />}
    {(failed || data?.error) && <Alert showIcon type={stale ? 'warning' : 'error'}
      title={stale ? labels.stale : labels.unavailable}
      action={latestBase && latestEntry ? <Button onClick={() => setLatest(true)}>{labels.latest}</Button>
        : <Button onClick={retry}>{t('common.retry')}</Button>} />}
    <div className="knowledge-sr" role="status" aria-atomic="true">
      {block && `${block.title} · ${more ? labels.fragment : labels.complete}`}
    </div>
    {block && <>
      <div className="knowledge-block-heading">
        {block.ordinal != null && <span>#{block.ordinal}</span>}
        <strong>{block.headingPath?.join(' / ') || block.title}</strong>
        {!!block.lines?.length && <span>{labels.lines} {block.lines.join('–')}</span>}
      </div>
      <Typography.Text type="secondary">
        {block.baseName || (block.source === 'experience' ? t('knowledge.sectionExperience') : labels.local)}
        {' · '}{labels.version} {block.revision}
      </Typography.Text>
      {block.source === 'experience' && <ExperienceDetails facts={block} />}
      <Typography.Text type={more ? 'warning' : 'secondary'}>
        {more ? block.nextCursor ? labels.fragment : labels.excerptOnly : labels.complete}
      </Typography.Text>
    </>}
    {(block || pending) && <pre ref={body} aria-busy={pending}
      className="knowledge-review-body" tabIndex={0}>{block?.content ?? step.prefix}</pre>}
    <div className="knowledge-document-actions">
      {block?.hasPrevious && <Button icon={<LeftOutlined aria-hidden />} onClick={() => move(block, 'PREVIOUS')}>{labels.previous}</Button>}
      {block?.nextCursor && <Button type="primary" onClick={() => move(block, 'CURRENT')}>{labels.more}</Button>}
      {block?.hasNext && <Button icon={<RightOutlined aria-hidden />} onClick={() => move(block, 'NEXT')}>{labels.next}</Button>}
    </div>
  </>;
}

export default function BlockDialog({ target, onClose }: { target?: BlockTarget; onClose: () => void }) {
  const labels = useDocumentLabels();
  return <Modal open={!!target} onCancel={onClose} footer={null} title={labels.read} centered destroyOnHidden
    className="knowledge-document-modal knowledge-reader" width="min(760px, calc(100vw - 24px))">
    {target && <Reader key={JSON.stringify([target.blockRef, target.baseId, target.documentId, target.revision])} target={target} />}
  </Modal>;
}
