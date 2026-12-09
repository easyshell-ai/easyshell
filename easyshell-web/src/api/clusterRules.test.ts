import { expect, it, vi } from 'vitest';
import request from './request';
import {
  getClusterRule, getClusterRuleBatches, getClusterRuleBatchHosts, getClusterRulePreviewHosts, pauseClusterRule,
  pinClusterRuleHost, previewClusterRule, publishClusterRule, refreshClusterRule, resumeClusterRule,
  retryClusterRule, unpinClusterRuleHost,
} from './clusterRules';
import type { RuleDraft } from '../types/clusterRules';

vi.mock('./request', () => ({ default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() } }));

const draft: RuleDraft = {
  name: 'Database hosts', description: '', rule: { operator: 'ALL', conditions: [{ type: 'UBUNTU' }] },
  schedule: { frequency: 'WEEKLY', dayOfWeek: 7, time: '02:30', zone: 'Europe/London' },
  autoAddFieldValues: { environment: 'Production' },
  customFields: [{ key: 'environment', label: 'Environment', type: 'text', required: true }],
};
const signal = new AbortController().signal;

it('requests previews and sends only their IDs when confirming a new or existing rule', () => {
  const edit = { ...draft, baseRuleVersion: 4, execution: 'TAKE_OVER' as const };
  previewClusterRule(undefined, draft, signal);
  previewClusterRule(42, edit, signal);
  getClusterRulePreviewHosts('preview/a', 'UNKNOWN', 2, 20, signal);
  publishClusterRule(undefined, 'preview/a', signal);
  publishClusterRule(42, 'preview-b', signal);
  expect(request.post).toHaveBeenCalledWith('/v1/cluster/rules/preview', draft, { signal });
  expect(request.post).toHaveBeenCalledWith('/v1/cluster/42/rule/preview', edit, { signal });
  expect(request.get).toHaveBeenCalledWith('/v1/cluster/rules/previews/preview%2Fa/hosts', { params: { impact: 'UNKNOWN', page: 2, size: 20 }, signal });
  expect(request.post).toHaveBeenCalledWith('/v1/cluster/rules', { previewId: 'preview/a' }, { signal });
  expect(request.put).toHaveBeenCalledWith('/v1/cluster/42/rule', { previewId: 'preview-b' }, { signal });
});

it('addresses rule controls, pinned host generations and actual batch result pages independently', () => {
  getClusterRule(42, signal);
  getClusterRuleBatches(42, 1, 20, signal);
  getClusterRuleBatchHosts(42, 18, 2, 20, signal);
  refreshClusterRule(42, signal);
  pauseClusterRule(42, signal);
  resumeClusterRule(42, signal);
  retryClusterRule(42, 18, signal);
  pinClusterRuleHost(42, 'host/a', 9, { '6': 'Production' }, signal);
  unpinClusterRuleHost(42, 'host/a', 9, signal);
  expect(request.get).toHaveBeenCalledWith('/v1/cluster/42/rule', { signal });
  expect(request.get).toHaveBeenCalledWith('/v1/cluster/42/rule/batches', { params: { page: 1, size: 20 }, signal });
  expect(request.get).toHaveBeenCalledWith('/v1/cluster/42/rule/batches/18/hosts', { params: { page: 2, size: 20 }, signal });
  for (const action of ['refresh', 'pause', 'resume', 'batches/18/retry']) {
    expect(request.post).toHaveBeenCalledWith(`/v1/cluster/42/rule/${action}`, undefined, { signal });
  }
  expect(request.put).toHaveBeenCalledWith('/v1/cluster/42/rule/pins/host%2Fa',
    { expectedGeneration: 9, customFieldValues: { '6': 'Production' } }, { signal });
  expect(request.delete).toHaveBeenCalledWith('/v1/cluster/42/rule/pins/host%2Fa', { params: { expectedGeneration: 9 }, signal });
});
