/** One websocket log frame may carry a batch of lines; keep every line prefixed. */
export function formatTaskLogLines(jobId: string | undefined, log: unknown): string[] {
  const prefix = `[${jobId?.slice(0, 8) || 'unknown'}]`;
  return String(log ?? '').split('\n').map((line) => `${prefix} ${line}`);
}
