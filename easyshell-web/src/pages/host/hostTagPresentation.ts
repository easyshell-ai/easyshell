import type { TagSuggestionCandidate } from '../../api/tagSuggestions';
import type { TagVO } from '../../types';

export const MAX_TAG_NAME_LENGTH = 64;
export const normalizeSuggestedTag = (name: string) => name.trim().normalize('NFC');
export const validTagName = (name: string) => !!name && name.length <= MAX_TAG_NAME_LENGTH && !/[\p{Cc}\p{Cs}]/u.test(name);

export interface TagCandidateChoice {
  tagName: string;
  agentIds: string[];
  skipped: boolean;
}

export function findExistingTag(candidate: TagSuggestionCandidate, tags: TagVO[], name: string) {
  return [candidate.existingTag, ...tags].find(tag => tag?.name === name);
}

export function candidateHostLabel(candidate: TagSuggestionCandidate, host: TagSuggestionCandidate['hosts'][number]) {
  if (!host.hostname) return host.agentId;
  return candidate.hosts.some(other => other.agentId !== host.agentId && other.hostname === host.hostname)
    ? `${host.hostname} (${host.agentId})` : host.hostname;
}
