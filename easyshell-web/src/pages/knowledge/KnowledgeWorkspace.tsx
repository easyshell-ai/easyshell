import { useCallback, useState } from 'react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import { getExtensions, type SkillInput } from '../../api/extensions';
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
  const loadExtensions = useCallback(async () => checked(await getExtensions(), t('knowledge.extensionsLoadFailed')), [t]);
  const isExtensions = section === 'mcp' || section === 'skills';
  const extensions = useRemote(loadExtensions, isExtensions, t('knowledge.extensionsLoadFailed'));

  if (section === 'library') return null;

  return <div className="knowledge-workspace">
    {section === 'experience' && <ExperiencePanel {...experienceProps} onDraft={setDraft} />}
    {section === 'skills' && <SkillsPanel extensions={extensions} onDraft={setDraft} />}
    {section === 'mcp' && <McpPanel extensions={extensions} pendingLookups={pendingLookups} />}
    {draft && <SkillEditor draft={draft} onClose={() => setDraft(null)} onSaved={() => {
      setDraft(null);
      message.success(t('knowledge.skillSaved'));
      if (section === 'skills') void extensions.reload();
      else onOpenSkills();
    }} />}
  </div>;
}
