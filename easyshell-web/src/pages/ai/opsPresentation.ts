import type { RecoverableChatRun } from '../../api/ai';
import type { Agent } from '../../types';

export function opsHostConnection(host?: Agent) {
  return host?.connected === false ? 0 : host?.status;
}

export const opsComparators = { GT: '>', GTE: '≥', LT: '<', LTE: '≤', EQ: '=' } as const;

export function opsComparator(value: string): string {
  if (value === 'NE') return '≠';
  return Object.hasOwn(opsComparators, value) ? opsComparators[value as keyof typeof opsComparators] : value;
}

export function opsCollectorUnit(collector?: string, unit?: string): string {
  if (unit === 'load' || collector === 'LOAD_AVERAGE_1M') return '';
  if (unit != null) return unit;
  return collector === 'DOCKER_BUILD_CACHE_RECLAIMABLE_GIB' || collector === 'DISK_ROOT_AVAILABLE_GIB' ? 'GiB' : '%';
}

export function opsSetupConclusion(run: RecoverableChatRun): string {
  let lastToolOffset = 0;
  for (const event of run.presentationEvents ?? []) {
    const offset = event.replyTextOffset;
    if (event.type === 'TOOL_CALL' && (!event.sessionId || event.sessionId === run.sessionId)
      && offset != null && Number.isInteger(offset) && offset >= lastToolOffset && offset <= run.content.length) {
      lastToolOffset = offset;
    }
  }
  return run.content.slice(lastToolOffset).trim();
}
