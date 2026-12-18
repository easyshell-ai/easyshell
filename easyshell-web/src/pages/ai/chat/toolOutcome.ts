const statuses = ['SUCCEEDED', 'ACCEPTED', 'REJECTED', 'FAILED', 'WAITING', 'CANCELLED', 'TIMED_OUT', 'UNKNOWN'] as const;

export interface ToolOutcome {
  invocationId: string;
  toolName: string;
  status: typeof statuses[number];
  code: string;
}

/** Only for the dedicated field on server events and sealed assistant segments. */
export function matchingToolOutcome(value: unknown, id?: string, name?: string): ToolOutcome | undefined {
  if (!value || typeof value !== 'object' || Array.isArray(value) || Object.keys(value).length !== 4) return;
  const { invocationId, toolName, status, code } = value as Partial<ToolOutcome>;
  if (typeof invocationId !== 'string' || invocationId !== id || !/^[A-Za-z0-9_.:-]{1,128}$/.test(invocationId)
    || typeof toolName !== 'string' || toolName !== name || !/^[A-Za-z0-9_-]{1,128}$/.test(toolName)
    || typeof status !== 'string' || !statuses.includes(status)
    || typeof code !== 'string' || !/^[A-Z][A-Z0-9_]{0,95}$/.test(code)) return;
  return { invocationId, toolName, status, code };
}
