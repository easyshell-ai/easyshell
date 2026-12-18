import request from './request';
import type { ApiResponse } from '../types';

export interface AvailableConnector {
  selection: string;
  name: string;
  description?: string;
  queryIds?: string[];
}

export const MAX_CONNECTOR_QUERY_IDS = 8;
const MAX_CONNECTOR_QUERY_LENGTH = 250;

export function isConnectorSelection(id: unknown): id is string {
  return typeof id === 'string' && id.length <= 128 && /^[\w-][\w.-]*:[1-9]\d{0,18}$/.test(id);
}

export function isQueryToken(value: unknown): value is string {
  return typeof value === 'string' && value.length > 0 && value.length <= MAX_CONNECTOR_QUERY_LENGTH
    && !/[\s\p{Cc}\p{Cf}]/u.test(value);
}

export function validConnectorQuery(ids?: readonly string[]): ids is readonly string[] {
  return Array.isArray(ids) && ids.length > 0 && ids.length <= MAX_CONNECTOR_QUERY_IDS
    && new Set(ids).size === ids.length && ids.every(isQueryToken) && ids.join(' ').length <= MAX_CONNECTOR_QUERY_LENGTH;
}

export function getAvailableConnectors(signal?: AbortSignal): Promise<ApiResponse<AvailableConnector[]>> {
  return request.get('/v1/knowledge/connectors/available', { signal });
}
