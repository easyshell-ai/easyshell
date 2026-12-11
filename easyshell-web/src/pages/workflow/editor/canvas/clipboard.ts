/**
 * Copy and paste with Ctrl+C and Ctrl+V (option 3). Regenerate pasted keys to
 * avoid collisions with existing nodes.
 *
 * Write serialized data to the browser clipboard for pasting across canvases
 * and retain a module-level fallback if the API is denied or unavailable,
 * including in Playwright. Both sources use the same parsing and validation
 * before any clipboard text enters the definition.
 */

import { edgeHandleOf, edgeIdFor, nextNodeKey, sourceHandlesForNode } from '../../graph';
import type { WorkflowEdge, WorkflowNode } from '../../types';

export const CLIPBOARD_MIME = 'application/easyshell-node';

export interface ClipboardPayload {
  nodes: WorkflowNode[];
  edges: WorkflowEdge[];
}

export const PASTE_OFFSET = { x: 40, y: 40 };

let fallbackClipboard: string | null = null;

/** Copy only edges whose two endpoints are both in the selection. */
export function buildClipboardPayload(nodes: WorkflowNode[], edges: WorkflowEdge[]): ClipboardPayload {
  const keys = new Set(nodes.map((n) => n.key));
  return {
    nodes: nodes.map((n) => ({ ...n, config: { ...n.config }, position: { ...n.position } })),
    edges: edges
      .filter((e) => keys.has(e.from) && keys.has(e.to))
      .map((e) => ({ ...e })),
  };
}

export function serializeClipboard(payload: ClipboardPayload): string {
  return JSON.stringify(payload);
}

export function parseClipboard(text: string): ClipboardPayload | null {
  if (!text || !text.trim()) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    return null;
  }
  if (typeof parsed !== 'object' || parsed === null) return null;
  const candidate = parsed as Partial<ClipboardPayload>;
  if (!Array.isArray(candidate.nodes)) return null;
  const nodes = candidate.nodes.filter(
    (n): n is WorkflowNode =>
      typeof n === 'object' && n !== null && typeof (n as WorkflowNode).key === 'string' && typeof (n as WorkflowNode).type === 'string'
  );
  if (nodes.length === 0) return null;
  const edges = Array.isArray(candidate.edges)
    ? candidate.edges.filter(
        (e): e is WorkflowEdge =>
          typeof e === 'object' && e !== null && typeof (e as WorkflowEdge).from === 'string' && typeof (e as WorkflowEdge).to === 'string'
      )
    : [];
  return { nodes, edges };
}

export interface PasteResult {
  nodes: WorkflowNode[];
  edges: WorkflowEdge[];
  /** Map old keys to fresh keys so the caller can select the pasted nodes. */
  keyMap: Record<string, string>;
}

/**
 * Regenerate keys, skipping both existing and newly assigned keys. Offset pasted
 * positions as a group so they do not exactly overlap the originals.
 */
export function pasteWithNewKeys(
  payload: ClipboardPayload,
  existingKeys: Iterable<string>,
  offset: { x: number; y: number } = PASTE_OFFSET
): PasteResult {
  const used = new Set(existingKeys);
  const keyMap: Record<string, string> = {};

  const nodes = payload.nodes.map((node) => {
    const newKey = nextNodeKey(used);
    used.add(newKey);
    keyMap[node.key] = newKey;
    return {
      ...node,
      key: newKey,
      position: { x: node.position.x + offset.x, y: node.position.y + offset.y },
    };
  });

  const edges = payload.edges
    .filter((e) => keyMap[e.from] && keyMap[e.to])
    .map((e) => {
      const from = keyMap[e.from];
      const to = keyMap[e.to];
      const sourceNode = nodes.find((node) => node.key === from);
      // Preserve explicit condition true/false and classifier class/default handles.
      // Infer a legacy handle from the condition only if no handle was stored.
      const handle = e.sourceHandle
        ? e.sourceHandle
        : edgeHandleOf(nodes, { from, condition: e.condition });
      // Check dynamic classifier handles against the copied node's config so pasted edges can still be published.
      const valid = !sourceNode || sourceHandlesForNode(sourceNode).includes(handle);
      return valid
        ? ({ ...e, id: edgeIdFor(from, handle, to), from, to } as WorkflowEdge)
        : null;
    })
    .filter((edge): edge is WorkflowEdge => edge !== null);

  return { nodes, edges, keyMap };
}

/** Write the clipboard payload to both the system clipboard and the fallback buffer; either can be read later. */
export async function writeClipboard(payload: ClipboardPayload): Promise<void> {
  const text = serializeClipboard(payload);
  fallbackClipboard = text;
  try {
    await navigator.clipboard?.writeText(text);
  } catch {
    // Permission was denied or the context is insecure. The fallback buffer already has the value.
  }
}

/** Read from the system clipboard first, falling back to the buffer if needed. */
export async function readClipboard(): Promise<ClipboardPayload | null> {
  try {
    const text = await navigator.clipboard?.readText();
    const parsed = parseClipboard(text || '');
    if (parsed) return parsed;
  } catch {
    // Permission was denied or the context is insecure. Read the fallback buffer.
  }
  return parseClipboard(fallbackClipboard || '');
}

/** Reset the fallback buffer in tests. */
export function resetClipboardFallback(): void {
  fallbackClipboard = null;
}
