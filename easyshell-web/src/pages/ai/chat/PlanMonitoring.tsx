import { useTranslation } from 'react-i18next';
import { normalizeLanguage } from '../../../i18n/localeResources';
import translations from '../../../i18n/planMonitoring.json';

type Props = { monitoring?: { activeRules: number; sampledRules: number } | null };

export function PlanMonitoring({ monitoring }: Props) {
  const { i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const counts = monitoring && Number.isSafeInteger(monitoring.activeRules) && Number.isSafeInteger(monitoring.sampledRules)
    && monitoring.sampledRules >= 0 && monitoring.sampledRules <= monitoring.activeRules ? monitoring : null;
  const next = !counts ? copy.unknown : counts.activeRules === 0 ? copy.none
    : counts.sampledRules === 0 ? copy.awaiting : counts.sampledRules < counts.activeRules ? copy.partial : copy.received;

  return <span className="chat-evidence-meta" aria-live="polite" aria-atomic="true">
    <span className="es-sr-only">{copy.current}</span>
    {counts && <>{copy.active}: {counts.activeRules} · {copy.sampled}: {counts.sampledRules}</>}
    <span className={counts ? 'es-sr-only' : undefined}>{next}</span>
  </span>;
}
