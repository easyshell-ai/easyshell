import { useCallback, useMemo } from 'react';
import { listOpsPlans, type OpsPlan, type OpsPlanInput } from '../../api/aiOps';
import { useOpsResource } from '../../hooks/useOpsResource';
import type { WorkspaceModelGroup } from '../../hooks/useWorkspaceModels';
import type { AiModelSettings } from '../../types';
import { canonicalAddress } from './opsPlanSave';

// A model-only suggestion may resolve to a connection only when there is a single match.
export function planModel(settings: AiModelSettings, groups: WorkspaceModelGroup[]) {
  const provider = settings.provider || '';
  const model = settings.model || '';
  const options = groups.flatMap(group => group.models);
  const matches = provider ? options.filter(item => item.provider === provider && item.model === model)
    : options.filter(item => model && (item.model === model || item.label === model));
  const match = matches.length === 1 ? matches[0] : undefined;
  return {
    value: { provider: match?.provider ?? provider, model: match?.model ?? model, reasoningEffort: settings.reasoningEffort },
    unavailable: !!(model || provider) && !match,
  };
}

const segmenter = Intl.Segmenter && new Intl.Segmenter(undefined, { granularity: 'word' });

function words(text: string) {
  const normalized = text.normalize('NFKC').toLowerCase();
  if (!segmenter) return normalized.match(/[\p{L}\p{N}]+/gu) ?? [];
  return Array.from(segmenter.segment(normalized)).filter(item => item.isWordLike).map(item => item.segment);
}

// Similarity is advisory. Require overlapping targets and a shared metric or substantial text overlap.
function similarIntent(goal: string[], plan: OpsPlan) {
  if (!goal.length) return false;
  const existing = new Set(words(`${plan.name} ${plan.objective}`));
  const shared = goal.filter(word => existing.has(word));
  return shared.some(word => /^(cpu|ram|memory|disk|gpu|load|uptime|latency|http|https|tcp|ping|ssl|tls|dns|iops)$/.test(word))
    || shared.length > goal.length / 2;
}

export function useSimilarPlans(active: boolean, type: OpsPlanInput['targetType'], targets: string[], objective: string) {
  const fingerprint = JSON.stringify([...targets].sort());
  const load = useCallback(async () => {
    const response = await listOpsPlans();
    const scope: string[] = JSON.parse(fingerprint);
    const selected = new Set(type ? scope : scope.map(canonicalAddress));
    return { ...response, data: response.data?.filter(candidate => (candidate.targetType ?? null) === type
      && (type ? candidate.targetIds : candidate.networkTargets?.map(canonicalAddress))?.some(id => selected.has(id))) };
  }, [type, fingerprint]);
  const enabled = active && targets.length > 0;
  const { data, error, loading, reload } = useOpsResource(load, undefined, enabled);
  const matches = useMemo(() => {
    if (!enabled || error || !data?.length) return [];
    const goal = [...new Set(words(objective))];
    return data.filter(plan => similarIntent(goal, plan));
  }, [enabled, data, error, objective]);
  return {
    matches,
    loading: enabled && loading, error: enabled && error, reload,
  };
}
