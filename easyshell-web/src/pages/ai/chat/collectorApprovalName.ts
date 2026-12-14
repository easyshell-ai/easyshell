/** Older chat history carries the server-generated name without an approval source. The Chinese prefix is legacy input only. */
export function parseCollectorApprovalName(name?: string | null) {
  const match = /^\[AI (?:Ops recurring collection|运维周期采集) \/ Every ([1-9]\d*)s\] ([\s\S]+)$/.exec(name ?? '');
  if (!match) return null;
  const seconds = Number(match[1]);
  return Number.isSafeInteger(seconds) ? { seconds, ruleName: match[2] } : null;
}
