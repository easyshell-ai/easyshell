import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Modal, Tag, Typography } from 'antd';
import { TagsOutlined } from '@ant-design/icons';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';
import { getTagList } from '../../api/tag';
import { subscribeSessionEpoch } from '../../api/request';
import {
  generateTagSuggestions, MAX_SUGGESTION_HOSTS, MAX_TAG_CANDIDATES, type TagSuggestionProposal,
} from '../../api/tagSuggestions';
import type { TagVO } from '../../types';
import TagSuggestionDraft from './TagSuggestionDraft';
import { candidateHostLabel, findExistingTag, normalizeSuggestedTag, validTagName, type TagCandidateChoice } from './hostTagPresentation';
import TagSuggestionReceipt from './TagSuggestionReceipt';
import { canRetryTagItem, suggestionError, useTagSuggestionApplication } from './useTagSuggestionApplication';

const { Text } = Typography;
const invalidResponse = 'TAG_SUGGESTIONS_INVALID_RESPONSE';
const unavailable = 'TAG_SUGGESTIONS_UNAVAILABLE';
const suggestionErrorKeys: Record<string, string> = {
  TAG_SUGGESTIONS_DISABLED: 'disabled',
  TAG_SUGGESTIONS_UNAVAILABLE: 'unavailable',
  TAG_SUGGESTIONS_INVALID_RESPONSE: 'invalidResponse',
  TAG_SUGGESTIONS_BUSY: 'busy',
  TAG_SUGGESTIONS_HOST_CHANGED: 'hostChanged',
  TAG_SUGGESTIONS_PROPOSAL_EXPIRED: 'proposalExpired',
  TAG_SUGGESTIONS_PROPOSAL_NOT_FOUND: 'proposalExpired',
  TAG_SUGGESTIONS_APPLICATION_EXPIRED: 'receiptExpired',
  TAG_SUGGESTIONS_APPLICATION_CONFLICT: 'invalidSelection',
  TAG_SUGGESTIONS_INVALID_SELECTION: 'invalidSelection',
};

interface ScopeHost { agentId: string; name: string }
type Stage = 'generating' | 'draft' | 'preview' | 'application' | 'unavailable';

function validateProposal(proposal: TagSuggestionProposal, agentIds: string[]): boolean {
  return !!proposal?.proposalId && Array.isArray(proposal.candidates) && proposal.candidates.length <= MAX_TAG_CANDIDATES
    && new Set(proposal.candidates.map(c => c.candidateId)).size === proposal.candidates.length
    && proposal.candidates.every(candidate => !!candidate.candidateId && !!candidate.name && Array.isArray(candidate.hosts)
      && new Set(candidate.hosts.map(host => host.agentId)).size === candidate.hosts.length
      && candidate.hosts.every(host => agentIds.includes(host.agentId) && Array.isArray(host.evidence)
        && host.evidence.every(entry => ['FACT', 'NAME_CLUE', 'EXISTING_TAG'].includes(entry.kind))));
}

export default function TagSuggestionReview({ scope, onChanged }: {
  scope: ScopeHost[];
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  const [stage, setStage] = useState<Stage | null>(null);
  const [requestedScope, setRequestedScope] = useState<ScopeHost[]>([]);
  const [proposal, setProposal] = useState<TagSuggestionProposal | null>(null);
  const [choices, setChoices] = useState<Record<string, TagCandidateChoice>>({});
  const [tags, setTags] = useState<TagVO[]>([]);
  const [failure, setFailure] = useState(unavailable);
  const suggestionRequest = useRef<AbortController | null>(null);
  const reviewBody = useRef<HTMLDivElement>(null);
  const stageHeading = useRef<HTMLHeadingElement>(null);
  const entry = useRef<HTMLDivElement>(null);
  const reopenButton = useRef<React.ComponentRef<typeof Button>>(null);
  const application = useTagSuggestionApplication(onChanged);
  const outcome = application.outcome;
  const hasPending = outcome.kind === 'receipt' && outcome.receipt.counts.pending > 0;
  const hasRetryable = outcome.kind === 'receipt' && outcome.receipt.items.some(canRetryTagItem);
  const errorText = (code?: string) => code === 'TAG_SUGGESTIONS_ACCESS_DENIED'
    ? t('hostTagSuggestions.reason.TAG_SUGGESTIONS_ACCESS_DENIED')
    : t(`hostTagSuggestions.error.${suggestionErrorKeys[code ?? '']}`, { defaultValue: t('common.requestFailed') });

  useEffect(() => {
    const unsubscribe = subscribeSessionEpoch(() => {
      suggestionRequest.current?.abort();
      suggestionRequest.current = null;
      setStage(null);
    });
    return () => {
      unsubscribe();
      suggestionRequest.current?.abort();
    };
  }, []);

  const close = () => {
    suggestionRequest.current?.abort();
    suggestionRequest.current = null;
    if (stage === 'application' && !application.busy && outcome.kind === 'receipt' && !hasPending && !hasRetryable) {
      application.finish();
    }
    setStage(null);
  };

  async function generate() {
    if (!scope.length || scope.length > MAX_SUGGESTION_HOSTS || application.recoverable
      || application.checking || application.busy || suggestionRequest.current) return;
    const request = new AbortController();
    suggestionRequest.current = request;
    setRequestedScope(scope);
    setProposal(null);
    setChoices({});
    setTags([]);
    setStage('generating');
    const agentIds = scope.map(host => host.agentId);
    try {
      const result = await generateTagSuggestions(agentIds, request.signal);
      if (request.signal.aborted) return;
      if (result.code !== 200 || !validateProposal(result.data, agentIds)) {
        setFailure(result.errorCode || (result.code === 200 ? invalidResponse : unavailable));
        setStage('unavailable');
        return;
      }
      const candidates = result.data.candidates.filter(candidate => candidate.hosts.length > 0);
      setChoices(Object.fromEntries(candidates.map(candidate => [
        candidate.candidateId, { tagName: candidate.name, agentIds: [], skipped: false },
      ])));
      setProposal({ ...result.data, candidates });
      setStage('draft');
      if (candidates.length) {
        void getTagList().then(response => {
          if (!request.signal.aborted && response.code === 200) setTags(response.data ?? []);
        }).catch(() => { /* A same-name tag will still be reused on the server. */ });
      }
    } catch (error) {
      if (!request.signal.aborted) {
        setFailure(suggestionError(error).code ?? unavailable);
        setStage('unavailable');
      }
    }
  }

  const resultKind = stage === 'application' ? outcome.kind : null;
  useEffect(() => {
    if (reviewBody.current) reviewBody.current.scrollTop = 0;
    if (stage !== 'generating') stageHeading.current?.focus({ preventScroll: true });
  }, [stage, resultKind]);

  const candidates = proposal?.candidates ?? [];
  const selected = candidates.filter(({ candidateId }) => !choices[candidateId].skipped && choices[candidateId].agentIds.length > 0);
  const selections = selected.map(({ candidateId }) => ({
    candidateId,
    tagName: normalizeSuggestedTag(choices[candidateId].tagName),
    agentIds: choices[candidateId].agentIds,
  }));
  const selectedCount = selections.reduce((total, selection) => total + selection.agentIds.length, 0);
  const canConfirm = selectedCount > 0 && selections.every(selection => validTagName(selection.tagName));
  const omittedCount = candidates.reduce((total, candidate) => total + candidate.hosts.length, 0) - selectedCount;
  const title = stage === 'preview' ? 'previewTitle'
    : stage === 'application' ? 'results'
      : stage === 'draft' ? 'candidates' : null;

  return <>
    <div className={`host-tag-suggestion-entry${scope.length > 0 || application.recoverable ? ' is-active' : ''}`} ref={entry} tabIndex={-1}>
      {scope.length > 0 && (
        <Text type="secondary" role="status" className="host-tag-scope-count">
          {t('hostTagSuggestions.scopeCount', { count: scope.length, max: MAX_SUGGESTION_HOSTS })}
        </Text>
      )}
      <Button
        size="small"
        icon={<TagsOutlined aria-hidden />}
        disabled={scope.length === 0 || scope.length > MAX_SUGGESTION_HOSTS || application.recoverable || application.checking || application.busy}
        onClick={() => void generate()}
      >
        {t('hostTagSuggestions.suggest')}
      </Button>
      {stage === null && application.recoverable && (
        <Button size="small" type="primary" ghost ref={reopenButton} onClick={() => {
          setStage('application');
          application.read();
        }}>
          {t('hostTagSuggestions.readReceipt')}
        </Button>
      )}
      <HelpTip title={t('hostTagSuggestions.scopeHint')} />
    </div>
    <Modal title={t('hostTagSuggestions.title')} open={stage !== null} onCancel={close} width={720}
      closable={false} mask={{ closable: false }} destroyOnHidden
      afterOpenChange={open => {
        if (open) stageHeading.current?.focus({ preventScroll: true });
        else if (document.activeElement === document.body) (reopenButton.current ?? entry.current)?.focus();
      }}
      footer={<div className="host-tag-actions">
        <Button onClick={close}>{t('common.close')}</Button>
        {stage === 'draft' && candidates.length > 0 && <Button type="primary"
          disabled={!canConfirm}
          onClick={() => setStage('preview')}>{t('hostTagSuggestions.preview')}</Button>}
        {stage === 'preview' && <>
          <Button onClick={() => setStage('draft')}>{t('common.back')}</Button>
          <Button type="primary" onClick={() => {
            if (!proposal || !canConfirm) return;
            setStage('application');
            application.confirm(proposal.proposalId, selections);
          }}>{t('hostTagSuggestions.confirm')}</Button>
        </>}
        {stage === 'application' && <>
          {(outcome.kind === 'unknown' || hasPending) && <Button disabled={application.busy} onClick={application.read}>
            {t('hostTagSuggestions.readReceipt')}
          </Button>}
          {(outcome.kind === 'missing' || hasPending) && <Button type="primary" disabled={application.busy}
            onClick={application.resume}>{t('hostTagSuggestions.resume')}</Button>}
          {!hasPending && hasRetryable && application.recoverable && <Button disabled={application.busy}
            onClick={() => { application.finish(); close(); }}>{t('hostTagSuggestions.finish')}</Button>}
        </>}
      </div>}>
      <div className="host-tag-review" ref={reviewBody}>
        {title && <h2 ref={stageHeading} tabIndex={-1}>{t(`hostTagSuggestions.${title}`)}</h2>}
        {(stage === 'generating' || stage === 'draft' || stage === 'unavailable') && <details>
          <summary>{t('hostTagSuggestions.scope', { count: requestedScope.length })}</summary>
          <ul>{requestedScope.map(host => <li key={host.agentId}>{host.name}</li>)}</ul>
        </details>}
        {stage === 'generating' && <p role="status">{t('hostTagSuggestions.generating')}</p>}
        {stage === 'unavailable' && <>
          <Alert type="warning" showIcon title={errorText(failure)} />
          {requestedScope[0] && <Link to={`/host/${encodeURIComponent(requestedScope[0].agentId)}#host-tags`}>
            {t('hostTagSuggestions.manualLink', { host: requestedScope[0].name })}
          </Link>}
        </>}
        {stage === 'draft' && (!candidates.length
          ? <Alert type="info" showIcon title={t('hostTagSuggestions.empty')} />
          : <>
            <p>{t('hostTagSuggestions.reviewHint')}</p>
            {candidates.map(candidate => <TagSuggestionDraft key={candidate.candidateId} candidate={candidate}
              tags={tags} choice={choices[candidate.candidateId]}
              onChange={choice => setChoices(previous => ({ ...previous, [candidate.candidateId]: choice }))} />)}
          </>)}
        {stage === 'preview' && <>
          <Alert type="info" showIcon title={t('hostTagSuggestions.impact')} />
          <p>{t('hostTagSuggestions.previewTotals', { count: selectedCount, omitted: omittedCount })}</p>
          <ul className="host-tag-hosts">
            {selected.map((candidate, index) => {
              const selection = selections[index];
              const existing = findExistingTag(candidate, tags, selection.tagName);
              return <li key={candidate.candidateId} className="host-tag-host">
                <Tag color={existing?.color ?? undefined}>{selection.tagName}</Tag>
                <Text type="secondary">{t(existing ? 'hostTagSuggestions.reuse' : 'hostTagSuggestions.reuseOrCreate')}</Text>
                <ul>{candidate.hosts.filter(host => selection.agentIds.includes(host.agentId))
                  .map(host => <li key={host.agentId}>{candidateHostLabel(candidate, host)}</li>)}</ul>
              </li>;
            })}
          </ul>
        </>}
        {stage === 'application' && <>
          {application.busy && <p role="status">{t('hostTagSuggestions.working')}</p>}
          {!application.busy && outcome.kind === 'unknown' && <Alert type="warning" showIcon
            title={t('hostTagSuggestions.unknown')} description={outcome.code && errorText(outcome.code)} />}
          {outcome.kind === 'missing' && <Alert type="info" showIcon title={t('hostTagSuggestions.missing')} />}
          {outcome.kind === 'error' && <Alert type="warning" showIcon title={errorText(outcome.code)} />}
          {outcome.kind === 'receipt' && <>
            {hasPending && <Alert type="info" showIcon title={t('hostTagSuggestions.pending')} />}
            <p>{t('hostTagSuggestions.impact')}</p>
            <TagSuggestionReceipt receipt={outcome.receipt} busy={application.busy} onRetry={application.retry} />
          </>}
        </>}
      </div>
    </Modal>
  </>;
}
