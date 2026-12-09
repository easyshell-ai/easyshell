import request from './request';
import type { ApiResponse, TagVO } from '../types';

export const MAX_SUGGESTION_HOSTS = 20;
export const MAX_TAG_CANDIDATES = 8;

export interface TagSuggestionEvidence {
  kind: 'FACT' | 'NAME_CLUE' | 'EXISTING_TAG';
  key?: string | null;
  value?: string | null;
  source?: string | null;
  observedAt?: string | null;
}

export interface TagSuggestionCandidate {
  candidateId: string;
  name: string;
  existingTag?: (Pick<TagVO, 'id' | 'name'> & { color: string | null }) | null;
  hosts: {
    agentId: string;
    hostname: string | null;
    generation: number;
    evidence: TagSuggestionEvidence[];
  }[];
}

export interface TagSuggestionProposal {
  proposalId: string;
  expiresAt: string;
  candidates: TagSuggestionCandidate[];
}

export interface TagSuggestionSelection {
  candidateId: string;
  tagName: string;
  agentIds: string[];
}

export interface TagApplicationConfirmation {
  applicationId: string;
  selections: TagSuggestionSelection[];
}

export interface TagApplicationItem {
  itemId: string;
  candidateId: string;
  agentId?: string | null;
  hostname?: string | null;
  tagId?: number | null;
  tagName: string;
  status: 'PENDING' | 'APPLIED' | 'ALREADY_PRESENT' | 'FAILED';
  reason?: string | null;
  retryable: boolean;
}

export interface TagApplication {
  applicationId: string;
  proposalId: string;
  expiresAt: string;
  counts: { pending: number; applied: number; alreadyPresent: number; failed: number };
  items: TagApplicationItem[];
}

const suggestionsPath = '/v1/hosts/tag-suggestions';
const applicationsPath = (proposalId: string) => `${suggestionsPath}/${encodeURIComponent(proposalId)}/applications`;
const receiptPath = (proposalId: string, applicationId: string) => `${applicationsPath(proposalId)}/${encodeURIComponent(applicationId)}`;

export function generateTagSuggestions(agentIds: string[], signal: AbortSignal): Promise<ApiResponse<TagSuggestionProposal>> {
  // Allow the single provider call (180 seconds) plus proposal validation and persistence.
  return request.post(suggestionsPath, { agentIds }, { signal, timeout: 195_000 });
}

export function applyTagSuggestions(proposalId: string, confirmation: TagApplicationConfirmation): Promise<ApiResponse<TagApplication>> {
  return request.post(applicationsPath(proposalId), confirmation);
}

export function readTagApplication(proposalId: string, applicationId: string): Promise<ApiResponse<TagApplication>> {
  return request.get(receiptPath(proposalId, applicationId));
}

export function retryTagApplication(proposalId: string, applicationId: string, itemIds: string[]): Promise<ApiResponse<TagApplication>> {
  return request.post(`${receiptPath(proposalId, applicationId)}/retry`, { itemIds });
}
