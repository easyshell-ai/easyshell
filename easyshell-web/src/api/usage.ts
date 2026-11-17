import request from './request';
import type { ApiResponse } from '../types';

export type UsageGroupBy = 'DAY' | 'MODEL' | 'AGENT' | 'SESSION';

export interface UsageMetrics {
  recordedCalls: number;
  calls: number;
  unknownCalls: number;
  unknownUsageCalls: number;
  pendingCalls: number;
  notSentCalls: number;
  knownInputTokens: number;
  knownOutputTokens: number;
  inputTokens: number | null;
  outputTokens: number | null;
  complete: boolean;
}

export interface UsageQuery {
  from: string;
  to: string;
  groupBy: UsageGroupBy;
  model?: string;
  agentId?: string;
  sessionId?: string;
  /** When a session is selected, include persisted delegated descendant sessions. */
  includeDescendants?: boolean;
  page: number;
  size: number;
}

export interface UsageReport {
  from: string;
  to: string;
  timezone: string;
  groupBy: UsageGroupBy;
  coverage: string;
  legacyChatCovered: boolean;
  historicalChatCovered: boolean;
  chatCoverage: string;
  firstRecordedChatAt: string | null;
  totals: UsageMetrics;
  own: UsageMetrics | null;
  descendants: UsageMetrics | null;
  descendantSessionCount: number;
  includeDescendants: boolean;
  items: { key: string; usage: UsageMetrics }[];
  page: number;
  size: number;
  totalGroups: number;
}

export function getActualUsage(params: UsageQuery, signal?: AbortSignal): Promise<ApiResponse<UsageReport>> {
  return request.get('/ai/usage', { params, signal });
}
