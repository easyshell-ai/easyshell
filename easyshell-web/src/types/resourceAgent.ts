/** Public resource identity contract; execution scope is never client supplied. */
export type ResourceType = 'HOST' | 'CLUSTER';
export type ResourceState = 'ACTIVE' | 'ARCHIVED' | 'UNAVAILABLE';
export type ResourceQualificationReason =
  | 'P1_SCOPE_NOT_ENABLED'
  | 'READ_ONLY_AVAILABLE'
  | 'TEMPLATE_UNAVAILABLE'
  | 'RESOURCE_ARCHIVED'
  | 'RESOURCE_MISSING'
  | 'HOST_IDENTITY_INVALID'
  | 'HOST_GENERATION_CHANGED'
  | 'CLUSTER_MEMBERSHIP_INVALID'
  | 'RESOURCE_LOOKUP_FAILED';

export interface ResourceQualification {
  historyReadable: boolean;
  resourceState: ResourceState;
  conversationAvailable: boolean;
  executionAvailable: boolean;
  reason: ResourceQualificationReason;
}

export interface ResourceAgentVO {
  id: string;
  resourceType: ResourceType;
  resourceId: string;
  resourceGeneration: number;
  displayName: string;
  templateKey: string;
  qualification: ResourceQualification;
}

/** Mirrors the existing chat session VO, independently of future team DTOs. */
export interface ResourceChatSessionVO {
  id: string;
  resourceAgentId: string | null;
  mode: 'DIRECT' | 'GROUP' | null;
  teamManaged: boolean;
  teamSchemaVersion: number | null;
  teamEnabledAt: string | null;
  archivedAt: string | null;
  revision: number | null;
  title: string | null;
  provider: string | null;
  messageCount: number | null;
  createdAt: string | null;
  updatedAt: string | null;
}

export interface ResourceChatSessionDetailVO {
  session: ResourceChatSessionVO;
  resourceAgent: ResourceAgentVO | null;
}

export interface ResolveResourceAgentRequest {
  resourceType: ResourceType;
  resourceId: string;
}

export interface CreateResourceChatSessionRequest {
  title: string | null;
}
