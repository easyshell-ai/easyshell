import { expect, it, vi } from 'vitest';
import request from './request';
import { applyTagSuggestions, generateTagSuggestions, readTagApplication, retryTagApplication } from './tagSuggestions';
import { addTagToAgent } from './tag';

vi.mock('./request', () => ({ default: { get: vi.fn(), post: vi.fn() } }));

it('uses the explicit host scope, extended provider timeout and immutable confirmation receipt paths', () => {
  const signal = new AbortController().signal;
  const proposalId = '3d080e54-e943-4b70-806c-193442ccca7c';
  const applicationId = 'e913d540-d9ec-458e-a52c-4adede10267c';
  const candidateId = '36d12f4a-e560-4c19-b13d-f6abeb671542';
  const itemId = '2f6cb442-7dbf-4a7c-8fd7-453d6f306bea';
  const agentIds = ['ag_explicit'];
  const confirmation = { applicationId, selections: [{ candidateId, tagName: 'env:reviewed', agentIds }] };
  const path = '/v1/hosts/tag-suggestions';
  generateTagSuggestions(agentIds, signal);
  applyTagSuggestions(proposalId, confirmation);
  readTagApplication(proposalId, applicationId);
  retryTagApplication(proposalId, applicationId, [itemId]);
  expect(request.post).toHaveBeenCalledWith(path, { agentIds }, { signal, timeout: 195_000 });
  expect(request.post).toHaveBeenCalledWith(`${path}/${proposalId}/applications`, confirmation);
  expect(request.get).toHaveBeenCalledWith(`${path}/${proposalId}/applications/${applicationId}`);
  expect(request.post).toHaveBeenCalledWith(`${path}/${proposalId}/applications/${applicationId}/retry`, { itemIds: [itemId] });
});

it('sends the exact confirmed manual tag name as an attachment precondition', () => {
  addTagToAgent(42, 'agent-a', ' env:日本語 ');
  expect(request.post).toHaveBeenCalledWith('/v1/tag/42/agent/agent-a', undefined, {
    params: { expectedName: ' env:日本語 ' },
  });
});
