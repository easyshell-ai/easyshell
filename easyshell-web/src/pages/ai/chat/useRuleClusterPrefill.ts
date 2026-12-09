import { useEffect, useRef } from 'react';
import type { SetStateAction } from 'react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';

export function hasRuleClusterCreateIntent(params: URLSearchParams): boolean {
  const intents = params.getAll('ruleCluster');
  return intents.length === 1 && intents[0] === 'create';
}

interface Options {
  requested: boolean;
  locationKey: string;
  ready: boolean;
  available: boolean;
  hasDraft: boolean;
  setInputValue: (value: SetStateAction<string>) => void;
  onConsumed: () => void;
}

export function useRuleClusterPrefill({
  requested, locationKey, ready, available, hasDraft, setInputValue, onConsumed,
}: Options) {
  const { t } = useTranslation();
  const consumed = useRef<string | null>(null);

  useEffect(() => {
    if (!requested || !ready || consumed.current === locationKey) return;
    consumed.current = locationKey;
    if (!available) {
      message.info(t('classificationGuide.chatUnavailable'));
    } else if (hasDraft) {
      message.info(t('classificationGuide.chatDraftKept'));
    } else {
      const starter = t('classificationGuide.chatStarter');
      setInputValue(value => value || starter);
    }
    onConsumed();
  }, [requested, locationKey, ready, available, hasDraft, setInputValue, onConsumed, t]);
}
