import { useTranslation } from 'react-i18next';
import { normalizeLanguage, type SupportedLanguage } from '../../../i18n/localeResources';
import translations from './connectorLabels.json';

export type Labels = typeof translations['en-US'];
const languages: Record<SupportedLanguage, Labels> = translations;

export function useConnectorLabels() {
  const { i18n } = useTranslation();
  return languages[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
}

export function explain(labels: Labels, code: string) {
  switch (code) {
    case 'EXTERNAL_ATTESTATION_REQUIRED': return labels.attest;
    case 'EXTERNAL_INVALID_DESCRIPTION': return labels.invalidName;
    case 'EXTERNAL_INVALID_DATASET': return labels.invalidDataset;
    case 'EXTERNAL_INVALID_ENDPOINT': case 'EXTERNAL_REDIRECT': return labels.endpointHint;
    case 'EXTERNAL_INVALID_MAPPING': case 'EXTERNAL_INVALID_REQUEST': return labels.invalidMapping;
    case 'EXTERNAL_REBIND_REQUIRED': return labels.rebind;
    case 'EXTERNAL_INVALID_AUTH': case 'EXTERNAL_INVALID_SECRET': case 'EXTERNAL_INVALID_HEADERS': return labels.invalidSecret;
    case 'EXTERNAL_TRIAL_REQUIRED': return labels.trialRequired;
    case 'EXTERNAL_INVALID_TERMS': return labels.termHint;
    case 'EXTERNAL_INVALID_QUERY': case 'EXTERNAL_QUERY_TOO_LONG': return labels.queryHint;
    case 'EXTERNAL_AUTH_FAILED': case 'EXTERNAL_FORBIDDEN': return labels.authFailed;
    case 'EXTERNAL_ADDRESS_DENIED': return labels.denied;
    case 'EXTERNAL_TIMEOUT': return labels.timeout;
    case 'EXTERNAL_RATE_LIMITED': return labels.rate;
    case 'EXTERNAL_INVALID_RESPONSE': case 'EXTERNAL_UNSUPPORTED_ENCODING': return labels.format;
    case 'EXTERNAL_RESPONSE_TOO_LARGE': return labels.tooLarge;
    case 'EXTERNAL_INACTIVE': case 'EXTERNAL_NOT_APPROVED': case 'EXTERNAL_NOT_FOUND': case 'EXTERNAL_DISABLED': return labels.blocked;
    case 'EXTERNAL_VERSION_CONFLICT': return labels.conflict;
    case 'EXTERNAL_CANCELLED': return labels.cancelled;
    default: return labels.unavailable;
  }
}
