import type { ApiResponse, OverlapPolicy } from '../types';
import request from './request';

export interface CalendarMoment {
  instant: string;
  local: string;
  offset: string;
}

const endpoint = '/v1/ai/scheduled-tasks';
let zones: Promise<string[]> | undefined;

export function scheduleZones() {
  if (!zones) {
    const response: Promise<ApiResponse<string[]>> = request.get(`${endpoint}/time-zones`);
    zones = response.then(({ code, data }) => {
      if (code !== 200 || !data?.length) throw new Error('Missing schedule regions');
      return data;
    }).catch(error => {
      zones = undefined;
      throw error;
    });
  }
  return zones;
}

export function schedulePreview(cronExpression: string, timeZone: string, overlapPolicy: OverlapPolicy,
  signal: AbortSignal): Promise<ApiResponse<CalendarMoment[]>> {
  return request.get(`${endpoint}/preview`, { params: { cronExpression, timeZone, overlapPolicy }, signal });
}
