import { useId, useState } from 'react';
import { BookOutlined, RightOutlined } from '@ant-design/icons';
import { Alert, Button } from 'antd';
import { useTranslation } from 'react-i18next';
import { BUILT_IN_PROMPT_MODULES, getBuiltInPrompts, type BuiltInPrompt } from '../../api/ai';
import { useSessionOwner } from '../../hooks/useSessionOwner';
import './BuiltInPromptCatalog.css';

function validPrompt(prompt: BuiltInPrompt) {
  return prompt && BUILT_IN_PROMPT_MODULES.includes(prompt.module) && typeof prompt.id === 'string'
    && Number.isInteger(prompt.version) && typeof prompt.sha256 === 'string' && typeof prompt.content === 'string';
}

export default function BuiltInPromptCatalog() {
  const { t } = useTranslation();
  const current = useSessionOwner();
  const panelId = useId();
  const [expanded, setExpanded] = useState(false);
  const [catalog, setCatalog] = useState<'idle' | 'loading' | 'error' | BuiltInPrompt[]>('idle');

  const load = async () => {
    if (!current() || catalog === 'loading') return;
    setCatalog('loading');
    try {
      const { code, data } = await getBuiltInPrompts();
      if (!current()) return;
      setCatalog(code === 200 && Array.isArray(data) && data.every(validPrompt) ? data : 'error');
    } catch {
      if (current()) setCatalog('error');
    }
  };

  return <section className="builtin-prompts">
    <h3>
      <button type="button" className="settings-section-title" aria-controls={panelId} aria-expanded={expanded}
        onClick={() => {
          setExpanded(!expanded);
          if (catalog === 'idle') void load();
        }}>
        <BookOutlined aria-hidden />
        <span>{t('aiConfig.prompts.title')}</span>
        <RightOutlined aria-hidden rotate={expanded ? 90 : 0} />
      </button>
    </h3>
    <div id={panelId} hidden={!expanded} className="builtin-prompts-body">
      <p>{t('aiConfig.prompts.hint')}</p>
      {catalog === 'loading' && <div role="status">{t('common.loading')}</div>}
      {catalog === 'error' && <Alert type="error" title={t('aiConfig.prompts.failed')}
        action={<Button onClick={load}>{t('common.retry')}</Button>} />}
      {Array.isArray(catalog) && (catalog.length === 0
        ? <div role="status">{t('aiConfig.prompts.empty')}</div>
        : BUILT_IN_PROMPT_MODULES.map(module => {
          const prompts = catalog.filter(prompt => prompt.module === module);
          if (!prompts.length) return null;
          const label = t(`aiConfig.prompts.modules.${module}`);
          return <section key={module} aria-label={label}>
            <h4>{label}</h4>
            {prompts.map(prompt => <details key={prompt.id}>
              <summary>
                <code lang="en">{prompt.id}</code>{' '}
                <span>{t('aiConfig.prompts.version', { version: prompt.version })}</span>
              </summary>
              <div className="builtin-prompt-text" lang="en">{prompt.content}</div>
              <div className="builtin-prompt-digest">SHA-256: <code>{prompt.sha256}</code></div>
            </details>)}
          </section>;
        }))}
    </div>
  </section>;
}
