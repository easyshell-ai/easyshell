export type ReferenceKind = 'record' | 'block';
export type ComposerResource = 'mcp' | 'skill' | 'knowledge' | ReferenceKind;

/** A partially typed or pasted directive must not be sent to an external source either. */
export function hasResourceDirective(text: string) {
  return /^\s*@(skill|mcp|knowledge|record|block):/.test(text);
}

// Only one separator belongs to the marker. Consume extra spacing with the next valid marker.
const marker = /^[ \t\r\n\f\v]*@(skill|mcp|knowledge|record|block):(\S+)(?:\r\n|[ \t\r\n\f\v]|$)/;
const resourceValues: Record<ComposerResource, RegExp> = {
  skill: /^ext_[a-f0-9]{40}(?:#[A-Za-z0-9._/-]{1,240})?$/,
  mcp: /^ext_[a-f0-9]{40}$/,
  knowledge: /^kb_[A-Za-z0-9_-]{1,61}$/,
  record: /^(?:ops|ops_plan|security_scan):[1-9][0-9]{0,18}$/,
  block: /^local:[A-Za-z0-9_-]{1,64}:[0-9]{1,19}:[0-9a-f]{64}:[1-9][0-9]{0,4}$/,
};

export function isReferenceValue(kind: ReferenceKind, value: string) {
  return resourceValues[kind].test(value);
}

export function splitDraftResources(text: string) {
  const selected = new Map<ComposerResource, string>();
  let body = text.trimStart();
  while (body) {
    const match = marker.exec(body);
    if (!match) break;
    const kind = match[1] as ComposerResource;
    if (selected.has(kind) || !resourceValues[kind].test(match[2])) break;
    selected.set(kind, match[2]);
    body = body.slice(match[0].length);
  }
  const hasReference = selected.has('record') || selected.has('block');
  // A malformed marker stays editable, but must not become a second source.
  const referenceConflict = /^\s*@(record|block):/.test(body)
    || (hasReference && (selected.size > 1 || hasResourceDirective(body)));
  return { selected, body: selected.size ? body : text, hasReference, referenceConflict };
}

export function composeResourceDraft(selected: ReadonlyMap<ComposerResource, string>, body: string) {
  return [...Array.from(selected, ([kind, id]) => `@${kind}:${id}`), body].join(' ');
}
