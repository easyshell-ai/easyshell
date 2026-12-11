/**
 * Shared DAG depth layout for the chat plan, editor layout, and read-only run
 * canvas (§4.1), without elkjs. Preserve the original behavior: a node's depth
 * is one plus its deepest dependency, or zero with no dependencies.
 */

export interface DepthEdge {
  from: string;
  to: string;
}

/**
 * Compute layer depth per node key, with edge.from upstream. Treat a node
 * already on the recursion stack as depth zero so malformed cyclic definitions
 * still render. Server validation rejects cycles at publish time.
 */
export function computeDepthMap(keys: string[], edges: DepthEdge[]): Map<string, number> {
  const depthMap = new Map<string, number>();
  const inProgress = new Set<string>();

  const calculateDepth = (key: string): number => {
    if (depthMap.has(key)) return depthMap.get(key)!;
    if (inProgress.has(key)) return 0;
    inProgress.add(key);
    const upstream = edges.filter((e) => e.to === key).map((e) => e.from);
    let depth = 0;
    if (upstream.length > 0) {
      const maxDep = Math.max(...upstream.map((u) => calculateDepth(u)));
      depth = maxDep + 1;
    }
    inProgress.delete(key);
    depthMap.set(key, depth);
    return depth;
  };

  keys.forEach((key) => calculateDepth(key));
  return depthMap;
}

/** Group by depth while preserving key order within each layer, as in DagPlanView. */
export function groupByDepth(keys: string[], depths: Map<string, number>): Map<number, string[]> {
  const layers = new Map<number, string[]>();
  keys.forEach((key) => {
    const depth = depths.get(key) || 0;
    if (!layers.has(depth)) layers.set(depth, []);
    layers.get(depth)!.push(key);
  });
  return layers;
}
