import { useCallback, useState } from 'react';
import { Alert, Button, Spin, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { getExtensionCapabilities, getExtensions, type SkillInput } from '../../api/extensions';
import type { KnowledgeBase } from '../../api/customKnowledge';
import ExperiencePanel from './ExperiencePanel';
import SkillsPanel, { SkillEditor } from './SkillsPanel';
import McpPanel from './McpPanel';
import { checked, useRemote } from './remote';

interface Props {
  section: 'library' | 'experience' | 'skills' | 'mcp';
  bases: KnowledgeBase[];
  basesLoading: boolean;
  basesError: string | null;
  onReloadBases: () => void;
  onSavedEntry: (baseId: string) => Promise<void>;
  onOpenLibrary: () => void;
  onOpenSkills: () => void;
}

export default function KnowledgeWorkspace({ section, onOpenSkills, ...experienceProps }: Props) {
  const { t } = useTranslation();
  const [draft, setDraft] = useState<SkillInput | null>(null);
  const [pendingLookups] = useState(() => new Map<string, string>());
  const loadCapabilities = useCallback(async () => checked(await getExtensionCapabilities(), t('knowledge.capabilitiesFailed')), [t]);
  const loadExtensions = useCallback(async () => checked(await getExtensions(), t('knowledge.extensionsLoadFailed')), [t]);
  const needsCapabilities = section === 'experience' || section === 'skills';
  const capabilities = useRemote(loadCapabilities, needsCapabilities, t('knowledge.capabilitiesFailed'));
  const isExtensions = section === 'mcp' || section === 'skills';
  const extensions = useRemote(loadExtensions, isExtensions, t('knowledge.extensionsLoadFailed'));
  const manage = capabilities.data?.manage === true && !capabilities.loading && !capabilities.error;

  if (section === 'library') return null;

  return <div className="knowledge-workspace">
    {needsCapabilities && capabilities.error && <Alert showIcon type="error" title={capabilities.error}
      action={<Button size="small" onClick={() => void capabilities.reload()}>{t('common.retry')}</Button>} />}
    {needsCapabilities && capabilities.loading && <Spin size="small" aria-label={t('knowledge.loadingCapabilities')} />}
    {section === 'experience' && <ExperiencePanel {...experienceProps} manage={manage} onDraft={setDraft} />}
    {section === 'skills' && <SkillsPanel extensions={extensions} manage={manage} onDraft={setDraft} />}
    {section === 'mcp' && <McpPanel extensions={extensions} pendingLookups={pendingLookups} />}
    {manage && draft && <SkillEditor draft={draft} onClose={() => setDraft(null)} onSaved={() => {
      setDraft(null);
      message.success(t('knowledge.skillSaved'));
      if (section === 'skills') void extensions.reload();
      else onOpenSkills();
    }} />}
  </div>;
}
