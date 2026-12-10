import request from './request';
import type { ApiResponse } from '../types';

export interface SetupRequest {
  setupToken: string;
  username: string;
  password: string;
  email?: string;
  externalUrl: string;
}

export const getSetupStatus = (signal?: AbortSignal): Promise<ApiResponse<{ initialized: boolean }>> =>
  request.get('/v1/setup/status', { signal, timeout: 5000 });
export const completeSetup = (data: SetupRequest): Promise<ApiResponse<void>> => request.post('/v1/setup/complete', data);
