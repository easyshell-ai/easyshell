import { useId, useState } from 'react';
import { BookOutlined, RightOutlined } from '@ant-design/icons';
import { Alert, Button } from 'antd';
import { useTranslation } from 'react-i18next';
import { BUILT_IN_PROMPT_MODULES, getBuiltInPrompts, getSavedCustomPrompts, type BuiltInPrompt, type SavedCustomPrompt } from '../../api/ai';
import { useSessionOwner } from '../../hooks/useSessionOwner';
import type { ApiResponse } from '../../types';
import './BuiltInPromptCatalog.css';

function validPrompt(prompt: BuiltInPrompt) {
  return prompt && BUILT_IN_PROMPT_MODULES.includes(prompt.module) && typeof prompt.id === 'string'
    && Number.isInteger(prompt.version) && typeof prompt.sha256 === 'string' && typeof prompt.content === 'string';
}

function validCustomPrompt(prompt: SavedCustomPrompt) {
  return prompt && typeof prompt.key === 'string' && typeof prompt.content === 'string'
    && (prompt.scope === 'PRIMARY_BASE' || prompt.scope === 'NOT_APPLIED');
}

function usePromptList<T>(request: () => Promise<ApiResponse<T[]>>, validate: (prompt: T) => boolean) {
  const current = useSessionOwner();
  const [catalog, setCatalog] = useState<'idle' | 'loading' | 'error' | T[]>('idle');

  const load = async () => {
    if (!current() || (catalog !== 'idle' && catalog !== 'error')) return;
    setCatalog('loading');
    try {
      const { code, data } = await request();
      if (!current()) return;
      setCatalog(code === 200 && Array.isArray(data) && data.every(validate) ? data : 'error');
    } catch {
      if (current()) setCatalog('error');
    }
  };
  return { catalog, load };
}

function SavedCustomPrompts() {
  const { t } = useTranslation();
  const { catalog, load } = usePromptList(getSavedCustomPrompts, validCustomPrompt);

  return <details className="saved-custom-prompts" onToggle={event => {
    if (event.target === event.currentTarget && event.currentTarget.open && catalog === 'idle') void load();
  }}>
    <summary><strong>{t('aiConfig.prompts.custom.title')}</strong></summary>
    <p>{t('aiConfig.prompts.custom.hint')}</p>
    {catalog === 'loading' && <div role="status">{t('common.loading')}</div>}
    {catalog === 'error' && <Alert type="error" title={t('aiConfig.prompts.custom.failed')}
      action={<Button onClick={load}>{t('common.retry')}</Button>} />}
    {Array.isArray(catalog) && (catalog.length === 0
      ? <div role="status">{t('aiConfig.prompts.custom.empty')}</div>
      : catalog.map(prompt => <details key={prompt.key}>
        <summary>
          <code>{prompt.key}</code>{' '}
          <span>{prompt.scope === 'PRIMARY_BASE' ? t('aiConfig.prompts.custom.primary') : t('aiConfig.prompts.custom.inactive')}</span>
        </summary>
        <div className="builtin-prompt-text" dir="auto">{prompt.content}</div>
      </details>))}
  </details>;
}

export default function BuiltInPromptCatalog() {
  const { t } = useTranslation();
  const panelId = useId();
  const [expanded, setExpanded] = useState(false);
  const { catalog, load } = usePromptList(() => getBuiltInPrompts(), validPrompt);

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
      {catalog !== 'idle' && <SavedCustomPrompts />}
    </div>
  </section>;
}
