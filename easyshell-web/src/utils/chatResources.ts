export type ComposerResource = 'mcp' | 'skill' | 'knowledge';

const marker = /^@(?:skill:(?<skill>ext_[a-f0-9]{40}(?:#[A-Za-z0-9._/-]{1,240})?)|mcp:(?<mcp>ext_[a-f0-9]{40})|knowledge:(?<knowledge>kb_[A-Za-z0-9_-]{1,61}))(?:[ \t\r\n\f\v]+|$)/;

export function splitDraftResources(text: string) {
  const selected = new Map<ComposerResource, string>();
  let body = text.trimStart();
  for (let i = 0; i < 3; i++) {
    const match = marker.exec(body);
    if (!match?.groups) break;
    const kind = match.groups.skill ? 'skill' : match.groups.mcp ? 'mcp' : 'knowledge';
    if (selected.has(kind)) break;
    selected.set(kind, match.groups[kind]);
    body = body.slice(match[0].length);
  }
  return { selected, body: selected.size ? body : text };
}

export function composeResourceDraft(selected: ReadonlyMap<ComposerResource, string>, body: string) {
  return [...Array.from(selected, ([kind, id]) => `@${kind}:${id}`), body].join(' ');
}
