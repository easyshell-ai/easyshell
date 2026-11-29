import { useEffect, useMemo, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { message } from 'antd';

export interface FindingReference {
  id: number;
  title: string;
}

/** The security page passes a positive finding id plus its encoded title. */
export function parseFindingReference(search: string): FindingReference | null {
  const params = new URLSearchParams(search);
  const rawId = params.get('finding');
  if (!rawId || !/^[1-9]\d*$/.test(rawId)) return null;
  const id = Number(rawId);
  if (!Number.isSafeInteger(id)) return null;
  return { id, title: (params.get('findingTitle') || '').trim() };
}

interface FindingPrefillOptions {
  search: string;
  inputValue: string;
  setInputValue: (value: string) => void;
}

/**
 * Prefill a composer reference once per finding id. The security page owns the
 * navigation; this hook never sends, stores or logs the finding itself.
 */
export function useFindingPrefill({ search, inputValue, setInputValue }: FindingPrefillOptions) {
  const { t } = useTranslation();
  const reference = useMemo(() => parseFindingReference(search), [search]);
  const appliedId = useRef<number | null>(null);

  useEffect(() => {
    if (!reference || appliedId.current === reference.id) return;
    appliedId.current = reference.id;
    if (inputValue.trim()) {
      message.info(t('workspace.findingDraftKept', { id: reference.id }));
      return;
    }
    setInputValue(reference.title
      ? t('workspace.findingPrefill', { id: reference.id, title: reference.title })
      : t('workspace.findingPrefillNoTitle', { id: reference.id }));
  }, [reference, inputValue, setInputValue, t]);
}
