/**
 * Data-only node form constants, types, and ID-list parsing. Keep these separate
 * from NodeConfigFields.tsx so react-refresh can restrict the component file's exports.
 *
 * The server executors define the exact keys, including script, targets, and
 * channels. Do not add frontend aliases that could drift from that contract.
 */

/** The six notification keys supported by ChannelMessageRouter.serviceMap. */
export const NOTIFY_CHANNELS = ['telegram', 'discord', 'dingtalk', 'slack', 'feishu', 'wechat-work'];

/** The four target modes recognized by ScriptExecNodeExecutor.resolveTargets. */
export const TARGETS_MODES = ['explicit', 'cluster', 'tag', 'variable'] as const;

export type TargetsMode = (typeof TARGETS_MODES)[number];

export interface TargetsValue {
  mode: TargetsMode;
  /** Explicit mode: agent IDs as strings from the agent protocol. */
  agentIds: string[];
  /** Cluster mode: numeric cluster IDs. */
  clusterIds: number[];
  /** Tag mode: numeric tag IDs. */
  tagIds: number[];
  /** Variable mode: path to an upstream host list, such as nodes.pick.output.hosts. */
  variableRef: string;
}

export const EMPTY_TARGETS: TargetsValue = {
  mode: 'explicit',
  agentIds: [],
  clusterIds: [],
  tagIds: [],
  variableRef: '',
};

/** Split ID lists on commas, semicolons, or whitespace. Remove blanks and duplicates in first-occurrence order. */
export function parseIdList(raw: string): string[] {
  const seen = new Set<string>();
  for (const piece of raw.split(/[,;\s]+/)) {
    const trimmed = piece.trim();
    if (trimmed) seen.add(trimmed);
  }
  return [...seen];
}

/** Format IDs for the text input, reversing parseIdList. */
export function joinIdList(ids: string[]): string {
  return (ids || []).join(', ');
}

/** Parse comma-separated numeric IDs and ignore nonnumeric items; the server validates the resulting IDs. */
export function parseNumberList(raw: string): number[] {
  const result: number[] = [];
  for (const piece of raw.split(/[,;\s]+/)) {
    const trimmed = piece.trim();
    if (!trimmed) continue;
    const value = Number(trimmed);
    if (Number.isFinite(value)) result.push(value);
  }
  return result;
}

export function joinNumberList(ids: number[]): string {
  return (ids || []).join(', ');
}
