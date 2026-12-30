import type { OpsNetworkBinding, OpsPlan, OpsPlanInput } from '../../api/aiOps';

export function sameSelection<T>(first: T[], second: T[]): boolean {
  return first.length === second.length && first.every((value, index) => value === second[index]);
}

export function sameBindings(first: OpsNetworkBinding[], second: OpsNetworkBinding[]): boolean {
  return first.length === second.length && second.every(binding => first.some(old =>
    old.probeId === binding.probeId && old.agentId === binding.agentId));
}

function options(values?: string[]) {
  return [...new Set((values ?? []).map(value => value.trim()))].sort();
}

// Match AiOpsNetworkEndpoint without rewriting raw paths, queries, or explicit default ports like URL does.
export function canonicalAddress(value: string): string {
  const address = value.trim();
  const parts = /^(https?:\/\/)?(\[[^\]]+\]|[^:/?]+)(?::(\d+))?([/?].*)?$/i.exec(address);
  if (!parts) return address.toLowerCase(); // Unbracketed IPv6 host.
  const [, scheme = '', host, port, suffix = ''] = parts;
  if (!scheme && port && port.length > 5) return address;
  if (!scheme && !port && !suffix && host.startsWith('[') && host.includes(':')) return host.slice(1, -1).toLowerCase();
  return `${scheme.toLowerCase()}${host.toLowerCase()}${port ? `:${Number(port)}` : ''}${suffix}`;
}

// Only an edit has a known plan ID. A creation is recovered exclusively by submission key.
export function matchesPlanSave(saved: OpsPlan, input: OpsPlanInput, previous: OpsPlan): boolean {
  if (saved.id !== previous.id) return false;
  if (saved.name !== input.name.trim() || saved.objective !== input.objective.trim()) return false;

  // Omitted settings retain their previous values; explicit empty selections clear them.
  const bindings = input.networkProbes ?? previous.networkProbes?.filter(item => input.probeIds.includes(item.probeId)) ?? [];
  const addresses = input.networkTargets ?? previous.networkTargets ?? [];
  const targetIds = input.targetIds.map(id => input.targetType === 'cluster'
    ? id.trim().replace(/^\+?0*(?=\d)/, '') : id.trim());
  return (saved.targetType ?? null) === input.targetType && sameSelection(saved.targetIds, [...new Set(targetIds)])
    && sameSelection(saved.probeIds, [...new Set(input.probeIds)])
    && sameSelection(saved.networkTargets ?? [], [...new Set(addresses.map(canonicalAddress))])
    && sameBindings(saved.networkProbes ?? [], bindings)
    && saved.enabled === input.enabled
    && (saved.autoConfigure ?? true) === (input.autoConfigure ?? previous.autoConfigure ?? true)
    && sameSelection(options(saved.autoApproveLevels), options(input.autoApproveLevels ?? previous.autoApproveLevels))
    && sameSelection(options(saved.incidentScriptLevels), options(input.incidentScriptLevels ?? previous.incidentScriptLevels))
    && saved.notifyCompleted === input.notifyCompleted
    && sameSelection(options(saved.notifyChannels), options(input.notifyChannels))
    && (saved.provider ?? '') === (input.provider?.trim() ?? '')
    && (saved.model ?? '') === (input.model?.trim() ?? '')
    && (saved.reasoningEffort ?? '') === (input.reasoningEffort ?? previous.reasoningEffort ?? '');
}
