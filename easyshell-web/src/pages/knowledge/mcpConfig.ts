import type { McpInput } from '../../api/extensions';

function object(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : undefined;
}

export function parseMcpConfig(text: string): McpInput[] {
  if (text.length > 64_000) throw new Error('invalid');
  const config = object(JSON.parse(text));
  const servers = object(config?.mcpServers ?? config?.servers ?? object(config?.mcp)?.servers);
  if (!servers) throw new Error('invalid');
  const entries = Object.entries(servers);
  if (!entries.length || entries.length > 32) throw new Error('invalid');
  return entries.flatMap(([name, raw]) => {
    const server = object(raw);
    if (!server || !name.trim() || name.trim().length > 128 || typeof server.url !== 'string'
        || server.command != null || (server.type != null && (typeof server.type !== 'string'
          || !['streamable-http', 'http', 'remote'].includes(server.type)))
        || (server.oauth != null && server.oauth !== false)) return [];
    try {
      const url = new URL(server.url);
      if (url.protocol !== 'https:' || url.username || url.password || url.hash) return [];
    } catch { return []; }
    const headers = server.headers == null ? undefined : object(server.headers);
    if (server.headers != null && (!headers || Object.values(headers).some(value => typeof value !== 'string'))) return [];
    return [{ name: name.trim(), sourceUrl: server.url.trim(), headers: headers as McpInput['headers'] }];
  });
}
