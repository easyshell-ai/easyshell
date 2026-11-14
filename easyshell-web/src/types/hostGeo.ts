/** Display-only geography. Never use these values for identity, scope, or execution decisions. */
export interface HostGeo {
  agentId: string;
  addressSource: 'agent_report' | 'connection' | 'legacy' | 'unknown';
  addressScope: 'public' | 'private' | 'loopback' | 'link_local' | 'reserved' | 'invalid' | 'unknown';
  countryCode: string | null;
  region: string | null;
  city: string | null;
  source: 'offline_geoip' | 'unknown';
  databaseVersion: string | null;
  lookedUpAt: string | null;
  unknownReason: 'NO_ADDRESS' | 'INVALID_ADDRESS' | 'NON_PUBLIC_ADDRESS' | 'NO_OFFLINE_DATABASE' | 'UNTRUSTED_ADDRESS' | null;
}
