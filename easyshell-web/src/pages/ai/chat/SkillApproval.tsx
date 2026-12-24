import { useState } from 'react';
import { Button, Tag } from 'antd';
import { CodeOutlined } from '@ant-design/icons';
import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex } from '@noble/hashes/utils.js';
import { useTranslation } from 'react-i18next';
import type { SkillExecution } from '../../../api/questions';
import { getSkillSnapshot } from '../../../api/skillLifecycle';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import type { PendingQuestionProps } from './ChatQuestionsDock';

function reviewable(skill: SkillExecution | null | undefined): skill is SkillExecution {
  if (!skill || !skill.skillId || !skill.name || !skill.path || !skill.digest
    || !Number.isSafeInteger(skill.revision) || skill.revision < 1
    || !['python', 'javascript'].includes(skill.language) || typeof skill.inputJson !== 'string'
    || maskChatSecrets(skill.inputJson) !== skill.inputJson) return false;
  try {
    const input: unknown = JSON.parse(skill.inputJson);
    return !!input && typeof input === 'object' && !Array.isArray(input);
  } catch {
    return false;
  }
}

export default function SkillApproval({ question, currentSessionId, busy, onDecide }: PendingQuestionProps) {
  const { t } = useTranslation();
  const skill = question.skillExecution;
  const canDecide = !!currentSessionId && currentSessionId === question.sessionId && question.state === 'PENDING';
  const valid = canDecide && reviewable(skill)
    && !question.multiple && !question.allowText && !question.allowSkip && !question.automaticallyApproved
    && question.options.length === 1 && question.options[0] === 'APPROVE_SKILL';
  const [source, setSource] = useState<string>();
  const [failed, setFailed] = useState(false);
  const [loading, setLoading] = useState(false);
  async function load() {
    if (!valid || loading || source !== undefined) return;
    setLoading(true);
    setFailed(false);
    try {
      const snapshot = await getSkillSnapshot(skill.skillId, skill.revision);
      if (snapshot.code !== 200 || snapshot.data?.revision.revision !== skill.revision) throw new Error();
      const files = JSON.parse(snapshot.data.definitionJson)?.files;
      if (!files || !Object.hasOwn(files, skill.path) || typeof files[skill.path] !== 'string') throw new Error();
      const text = files[skill.path];
      if (!text.trim() || maskChatSecrets(text) !== text || bytesToHex(sha256(text)) !== skill.digest) throw new Error();
      setSource(text);
    } catch {
      setFailed(true);
    } finally {
      setLoading(false);
    }
  }
  return <section className="workspace-question-card workspace-skill-approval">
    <div className="workspace-question-head">
      <span><CodeOutlined aria-hidden /> {t('questions.skillSandbox')}</span>
      {valid && <Tag>{skill.language === 'python' ? 'Python' : 'JavaScript'}</Tag>}
    </div>
    {valid ? <>
      <div><strong>{skill.name}</strong> · {t('knowledge.skillRevision', { number: skill.revision })}</div>
      <code>{skill.path}</code>
      <small>SHA-256 · {skill.digest}</small>
      <details onToggle={event => { if (event.currentTarget.open) void load(); }}>
        <summary>{t('questions.skillSource')}</summary>
        {failed ? <span role="alert">{t('questions.skillUnverified')}</span>
          : source === undefined ? t('common.loading') : <pre dir="ltr" tabIndex={0}>{source}</pre>}
      </details>
      <div>{t('questions.skillInput')}</div>
      <pre dir="ltr" tabIndex={0}>{skill.inputJson}</pre>
    </> : <div role="alert">{t('knowledge.skillBodyUnavailable')}</div>}
    <div className="workspace-question-actions">
      <Button danger disabled={!canDecide || busy} onClick={() => void onDecide(question.id, {
        action: 'REJECT', expectedVersion: question.version,
      })}>{t('questions.reject')}</Button>
      <Button type="primary" disabled={!valid || source === undefined || busy} onClick={() => void onDecide(question.id, {
        action: 'ANSWER', values: ['APPROVE_SKILL'], expectedVersion: question.version,
      })}>{t('questions.skillOnce')}</Button>
    </div>
  </section>;
}
