import { Button, Checkbox, Input, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TagSuggestionCandidate, TagSuggestionEvidence } from '../../api/tagSuggestions';
import type { TagVO } from '../../types';
import { formatTime } from '../../utils/format';
import { candidateHostLabel, findExistingTag, MAX_TAG_NAME_LENGTH, normalizeSuggestedTag, validTagName, type TagCandidateChoice } from './hostTagPresentation';

const { Text } = Typography;

function EvidenceList({ evidence }: { evidence: TagSuggestionEvidence[] }) {
  const { t } = useTranslation();
  if (!evidence.length) return <Text type="secondary">{t('hostTagSuggestions.noEvidence')}</Text>;
  return <ul className="host-tag-evidence">
    {evidence.map(({ kind, key, value, source, observedAt }, index) => {
      const label = key && t(`hostTagSuggestions.fact.${key}`, { defaultValue: t(`hostFacts.fact.${key}`, { defaultValue: key }) });
      const detail = kind === 'FACT' && (value === 'true' || value === 'false') ? t(value === 'true' ? 'common.yes' : 'common.no') : value;
      const provenance = [source && t(`hostTagSuggestions.source.${source}`, { defaultValue: source }),
        observedAt && formatTime(observedAt)].filter(Boolean).join(' · ');
      return <li key={index}>
        <Tag color={kind === 'NAME_CLUE' ? 'warning' : 'blue'}>{t(`hostTagSuggestions.evidence.${kind}`)}</Tag>
        {(label || detail) && <div>{[label, detail].filter(Boolean).join(': ')}</div>}
        {provenance && <Text style={{ color: 'var(--es-color-text)' }}>{provenance}</Text>}
      </li>;
    })}
  </ul>;
}

export default function TagSuggestionDraft({ candidate, choice, tags, onChange }: {
  candidate: TagSuggestionCandidate;
  choice: TagCandidateChoice;
  tags: TagVO[];
  onChange: (choice: TagCandidateChoice) => void;
}) {
  const { t } = useTranslation();
  const inputId = `suggested-tag-${candidate.candidateId}`;
  const tagName = normalizeSuggestedTag(choice.tagName);
  const existing = findExistingTag(candidate, tags, tagName);
  const invalid = !!choice.agentIds.length && !validTagName(tagName);
  const proposedExistingName = candidate.existingTag?.name;
  return (
    <fieldset className="host-tag-candidate">
      <legend>{candidate.name}</legend>
      <Button size="small" onClick={() => onChange({
        ...choice, skipped: !choice.skipped, agentIds: [],
      })}>{t(choice.skipped ? 'hostTagSuggestions.restoreCandidate' : 'hostTagSuggestions.skipCandidate')}</Button>
      {choice.skipped ? <Text type="secondary">{t('hostTagSuggestions.skippedCandidate')}</Text> : <>
        <label htmlFor={inputId}>{t('hostTagSuggestions.tagName')}</label>
        <Input id={inputId} maxLength={MAX_TAG_NAME_LENGTH} value={choice.tagName}
          status={invalid ? 'error' : undefined} aria-invalid={invalid} aria-describedby={`${inputId}-hint`}
          onChange={event => onChange({ ...choice, tagName: event.target.value })} />
        <Text id={`${inputId}-hint`} type={invalid ? 'danger' : 'secondary'}>
          {invalid ? t('hostTagSuggestions.nameInvalid', { max: MAX_TAG_NAME_LENGTH }) : existing ? <>
            {t('hostTagSuggestions.reuse')} <Tag color={existing.color ?? undefined}>{existing.name}</Tag>
          </> : t('hostTagSuggestions.reuseOrCreate')}
        </Text>
        {proposedExistingName && choice.tagName !== proposedExistingName &&
          <Button size="small" onClick={() => onChange({ ...choice, tagName: proposedExistingName })}>
            {t('hostTagSuggestions.useExisting', { name: proposedExistingName })}
          </Button>}
        <ul className="host-tag-hosts">
          {candidate.hosts.map(host => <li key={host.agentId} className="host-tag-host">
            <Checkbox checked={choice.agentIds.includes(host.agentId)}
              aria-label={t('hostTagSuggestions.applyHost', { host: candidateHostLabel(candidate, host) })}
              onChange={event => onChange({ ...choice, agentIds: event.target.checked
                ? [...choice.agentIds, host.agentId] : choice.agentIds.filter(id => id !== host.agentId) })}>
              <strong>{candidateHostLabel(candidate, host)}</strong>
            </Checkbox>
            <EvidenceList evidence={host.evidence} />
          </li>)}
        </ul>
      </>}
    </fieldset>
  );
}
