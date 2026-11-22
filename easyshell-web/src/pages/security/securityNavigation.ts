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
