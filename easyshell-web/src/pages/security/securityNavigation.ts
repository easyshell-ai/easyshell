export type SecurityConsoleTab = 'findings' | 'scans' | 'schedules';

export function securityFindingChatPath(findingId: number, title?: string | null): string {
  if (!Number.isInteger(findingId) || findingId <= 0) return '/ai/chat';
  const params = new URLSearchParams();
  params.set('finding', String(findingId));
  if (title && title.trim()) {
    params.set('findingTitle', title.trim());
  }
  const query = params.toString();
  return query ? `/ai/chat?${query}` : '/ai/chat';
}

export function securityScanDetailPath(scanId: number): string {
  if (!Number.isInteger(scanId) || scanId <= 0) return '/security?tab=scans';
  return `/security/scans/${scanId}`;
}

export function securityScanChatPath(aiSessionId?: string | null): string {
  const session = typeof aiSessionId === 'string' ? aiSessionId.trim() : '';
  if (!session) return '/ai/chat';
  return `/ai/chat?session=${encodeURIComponent(session)}`;
}

export function securityCenterPath(options?: {
  tab?: SecurityConsoleTab;
  scanId?: number | null;
}): string {
  const params = new URLSearchParams();
  if (options?.tab && options.tab !== 'findings') {
    params.set('tab', options.tab);
  }
  if (options?.scanId != null && Number.isInteger(options.scanId) && options.scanId > 0) {
    if (options.tab === 'findings') params.set('tab', 'findings');
    params.set('scanId', String(options.scanId));
  }
  const query = params.toString();
  return query ? `/security?${query}` : '/security';
}
