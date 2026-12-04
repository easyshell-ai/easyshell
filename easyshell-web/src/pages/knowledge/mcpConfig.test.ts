import { describe, expect, it } from 'vitest';
import { parseMcpConfig } from './mcpConfig';

describe('MCP JSON import', () => {
  it('recognizes Cursor service names and preserves the authenticated URL for submission', () => {
    const url = 'https://catalog.example/mcp?key=fixture-only';
    expect(parseMcpConfig(JSON.stringify({ mcpServers: {
      '公开目录': { type: 'streamable-http', url },
      local: { command: 'not-executed' },
    } }))).toEqual([{ name: '公开目录', sourceUrl: url }]);
  });

  it('recognizes servers maps and ignores services requiring unsupported transports or OAuth', () => {
    expect(parseMcpConfig(JSON.stringify({ servers: {
      catalog: { type: 'http', url: 'https://catalog.example/mcp', headers: { 'X-API-Key': 'fixture' } },
      old: { type: 'sse', url: 'https://catalog.example/sse' },
      oauth: { type: 'remote', url: 'https://catalog.example/oauth', oauth: {} },
    } }))).toEqual([{ name: 'catalog', sourceUrl: 'https://catalog.example/mcp', headers: { 'X-API-Key': 'fixture' } }]);
  });
});
