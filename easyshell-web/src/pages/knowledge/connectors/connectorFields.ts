import { requestFields, responseFields, type Connector, type Mapping, type MappingField } from '../../../api/connectorManagement';
import type { Labels } from './labels';

interface Constant {
  id: number;
  path: string;
  value: string;
}

export interface Draft {
  type: Connector['type'];
  name: string;
  description: string;
  endpoint: string;
  datasetId: string;
  auth: Connector['auth'];
  paths: Partial<Record<MappingField, string>>;
  constants: Constant[];
  sharedDataset: boolean;
  modelUse: boolean;
}

const fields = [...requestFields, ...responseFields];

export function initialDraft(source?: Connector): Draft {
  const mapping = source?.mapping;
  return {
    type: source?.type ?? 'HTTP_JSON', name: source?.name ?? '', description: source?.description ?? '',
    endpoint: source?.endpoint ?? '', datasetId: source?.datasetId ?? '', auth: source?.auth ?? 'NONE',
    paths: Object.fromEntries(fields.map(key => [key, mapping?.[key] ?? ''])),
    constants: Object.entries(mapping?.constants ?? {}).map(([path, value], id) => ({ id, path, value })),
    sharedDataset: false, modelUse: false,
  };
}

export function mappingOf(draft: Draft): Mapping | undefined {
  if (draft.type === 'DIFY') return;
  const mapping: Mapping = {};
  for (const key of fields) {
    const value = draft.paths[key]?.trim();
    if (value) mapping[key] = value;
  }
  if (draft.constants.length) {
    mapping.constants = Object.fromEntries(draft.constants.map(row => [row.path.trim(), row.value]));
  }
  return Object.keys(mapping).length ? mapping : undefined;
}

export function canRetain(draft: Draft, source?: Connector) {
  const constants = source?.mapping?.constants ?? {};
  return !!source?.secretConfigured && source.auth === draft.auth && source.type === draft.type
    && source.endpoint === draft.endpoint.trim() && (source.datasetId ?? '') === draft.datasetId.trim()
    && Object.keys(constants).length === draft.constants.length
    && draft.constants.every(row => constants[row.path.trim()] === row.value);
}

function validPath(value: string, response: boolean) {
  const parts = value.split('.');
  return value.length <= 128 && parts.length <= 8 && parts.every(part => {
    const name = response ? part.replace(/\[(0|[1-9]\d?)\]$/, '') : part;
    return /^[a-zA-Z_][a-zA-Z0-9_-]{0,47}$/.test(name) && !/^(__proto__|prototype|constructor|class)$/i.test(name);
  });
}

function validEndpoint(draft: Draft) {
  const url = draft.endpoint.trim();
  const parsed = /^https:\/\/([a-z0-9.-]+)(?::443)?(\/[A-Za-z0-9._~/-]*)?$/i.exec(url);
  if (!parsed || url.length > 2048) return false;
  const [, host, path = ''] = parsed;
  if (host.length > 253 || !/\.[a-z][a-z0-9-]*$/i.test(host)
    || !host.split('.').every(label => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/i.test(label))
    || path.includes('//') || /\/\.{1,2}(?:\/|$)/.test(path)) return false;
  return draft.type !== 'DIFY' || (/^(?:\/[a-zA-Z0-9_-]+){0,16}\/v[1-9]\d{0,3}\/?$/.test(path)
    && `${url.replace(/\/$/, '')}/datasets/${draft.datasetId.trim()}/retrieve`.length <= 2048);
}

const sensitive = /auth|bearer|cookie|credential|passw(?:or)?d|pwd|secret|token|key|signature|private|^(?:sk[-_]|gh[pousr]_|github_pat_|akia|asia[0-9]|xox[baprs]-)|[a-z0-9_-]{32,}/i;
export type Errors = Record<string, keyof Labels>;

export function validate(draft: Draft, secret: string, retain: boolean): Errors {
  const errors: Errors = {};
  if (!draft.name.trim()) errors.name = 'invalidName';
  if (!validEndpoint(draft)) errors.endpoint = draft.type === 'DIFY' ? 'difyHint' : 'endpointHint';
  if (draft.type === 'DIFY') {
    if (!/^[a-zA-Z0-9][a-zA-Z0-9_-]{0,127}$/.test(draft.datasetId.trim())) errors.datasetId = 'invalidDataset';
  } else {
    const used: string[] = [];
    function requestPath(path: string, field: string) {
      if (!validPath(path, false) || used.some(other =>
        other === path || other.startsWith(`${path}.`) || path.startsWith(`${other}.`))) errors[field] = 'invalidMapping';
      used.push(path);
    }
    for (const key of requestFields) requestPath(draft.paths[key]?.trim() || key, key);
    for (const key of responseFields) {
      if (!validPath(draft.paths[key]?.trim() || key, true)) errors[key] = 'invalidMapping';
    }
    for (const { id, path, value } of draft.constants) {
      requestPath(path.trim(), `path-${id}`);
      if (sensitive.test(path)) errors[`path-${id}`] = 'invalidMapping';
      if (!/^[\p{L}\p{N}][\p{L}\p{N} _-]{0,63}$/u.test(value) || sensitive.test(value)) errors[`value-${id}`] = 'constantHint';
    }
  }
  if (draft.auth !== 'NONE' && (secret || !retain)) {
    const valid = draft.auth === 'BEARER'
      ? secret.length <= 2041 && /^[A-Za-z0-9._~+/-]+=*$/.test(secret)
      : /^[!-~]{1,2048}$/.test(secret);
    if (!valid || secret.includes('${')) errors.secret = 'invalidSecret';
  }
  if (!draft.sharedDataset) errors.sharedDataset = 'attest';
  if (!draft.modelUse) errors.modelUse = 'attest';
  return errors;
}
