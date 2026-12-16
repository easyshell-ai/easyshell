import request from './request';
import type { ApiResponse } from '../types';

export interface AvailableConnector {
  selection: string;
  name: string;
  description?: string;
}

export function getAvailableConnectors(signal?: AbortSignal): Promise<ApiResponse<AvailableConnector[]>> {
  return request.get('/v1/knowledge/connectors/available', { signal });
}
