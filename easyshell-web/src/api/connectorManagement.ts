import type { ApiResponse } from '../types';
import { businessErrorCode } from '../i18n/visibleError';
import { getAvailableConnectors, isConnectorSelection, isQueryToken } from './availableConnectors';
import request from './request';

export const requestFields = ['query', 'topK', 'cursor'] as const;
export const responseFields = ['items', 'nextCursor', 'id', 'revision', 'title', 'content', 'score', 'complete'] as const;
export type MappingField = (typeof requestFields)[number] | (typeof responseFields)[number];
export type Mapping = Partial<Record<MappingField, string | null>> & { constants?: Record<string, string> };

interface Settings {
  name: string;
  description: string;
  type: 'HTTP_JSON' | 'DIFY';
  endpoint: string;
  datasetId?: string | null;
  auth: 'NONE' | 'BEARER' | 'API_KEY';
  mapping?: Mapping | null;
}

export interface Connector extends Settings {
  id: string;
  version: number;
  secretConfigured: boolean;
  enabled: boolean;
  automatic: boolean;
  terms: string[];
  trialPassed: boolean;
  lastTrialAt?: string | null;
  latencyMs?: number | null;
  failure?: string | null;
}

export interface ConnectorInput extends Settings {
  secret?: string;
  sharedDataset: true;
  modelUse: true;
}

export interface Trial {
  connector: Connector;
  items: { title: string; snippet: string; complete: boolean }[];
  truncated: boolean;
}

export type Action =
  | { kind: 'save'; input: ConnectorInput; source?: Connector }
  | { kind: 'enable' | 'disable' | 'test' | 'clearLegacy'; source: Connector }
  | { kind: 'try'; source: Connector; query: string };

const base = '/v1/knowledge/connectors';

// Never surface transport messages or exception objects containing request credentials.
export function connectorError(error: unknown): string {
  const failure = error as { response?: { data?: ApiResponse<unknown> }; message?: string; errorCode?: string; code?: number };
  const body = failure?.response?.data ?? failure;
  const code = body && businessErrorCode(body);
  if (code && /^EXTERNAL_[A-Z0-9_]{1,54}$/.test(code)) return code;
  return body?.code === 409 ? 'EXTERNAL_VERSION_CONFLICT' : 'EXTERNAL_UNAVAILABLE';
}

function checked<T>(response: ApiResponse<T>): T {
  if (response?.code !== 200 || response.data == null) throw new Error(connectorError(response));
  return response.data;
}

function valid(row: Connector) {
  return typeof row?.id === 'string' && /^[a-zA-Z0-9_-]+$/.test(row.id) && Number.isSafeInteger(row.version)
    && typeof row.name === 'string' && typeof row.endpoint === 'string' && Array.isArray(row.terms)
    && row.terms.every(term => typeof term === 'string') && (row.type === 'DIFY' || row.type === 'HTTP_JSON')
    && ['API_KEY', 'BEARER', 'NONE'].includes(row.auth) && typeof row.enabled === 'boolean'
    && typeof row.automatic === 'boolean' && typeof row.trialPassed === 'boolean';
}

function connector(row: Connector) {
  if (!valid(row)) throw new Error('EXTERNAL_INVALID_RESPONSE');
  return row;
}

export async function listConnectors(signal: AbortSignal): Promise<Connector[]> {
  const rows = checked(await request.get<never, ApiResponse<Connector[]>>(base, { signal }));
  if (!Array.isArray(rows) || !rows.every(valid)) throw new Error('EXTERNAL_INVALID_RESPONSE');
  return rows;
}

export async function publishedVersions(signal: AbortSignal) {
  const rows = checked(await getAvailableConnectors(signal));
  return new Set(rows.filter(row => isConnectorSelection(row?.selection) && typeof row.name === 'string' && row.name.trim()
    && Array.isArray(row.queryIds) && row.queryIds.some(isQueryToken)).map(row => row.selection));
}

export async function manageConnector(action: Action, signal: AbortSignal): Promise<{ connector: Connector; trial?: Trial }> {
  const { source } = action;
  const path = source ? `${base}/${encodeURIComponent(source.id)}` : base;
  if (action.kind === 'save') {
    const response = source
      ? await request.put<never, ApiResponse<Connector>>(path, { ...action.input, version: source.version }, { signal })
      : await request.post<never, ApiResponse<Connector>>(path, action.input, { signal });
    return { connector: connector(checked(response)) };
  }
  const body = { version: action.source.version,
    ...(action.kind === 'try' && { query: action.query }),
    ...(action.kind === 'clearLegacy' && { automatic: false, terms: [] }),
  };
  const url = `${path}/${action.kind === 'clearLegacy' ? 'automatic' : action.kind}`;
  if (action.kind === 'test' || action.kind === 'try') {
    const trial = checked(await request.post<never, ApiResponse<Trial>>(url, body, { signal }));
    if (!Array.isArray(trial.items) || trial.items.some(item => typeof item?.title !== 'string'
      || typeof item.snippet !== 'string' || typeof item.complete !== 'boolean')) throw new Error('EXTERNAL_INVALID_RESPONSE');
    return { connector: connector(trial.connector), trial: action.kind === 'try' ? trial : undefined };
  }
  const next = connector(checked(await request.post<never, ApiResponse<Connector>>(url, body, { signal })));
  if (action.kind === 'clearLegacy' && (next.automatic || next.terms.length)) throw new Error('EXTERNAL_INVALID_RESPONSE');
  return { connector: next };
}
