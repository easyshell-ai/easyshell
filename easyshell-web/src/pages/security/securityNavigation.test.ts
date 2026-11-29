import { describe, expect, it } from 'vitest';
import { securityFindingChatPath } from './securityNavigation';

describe('securityFindingChatPath', () => {
  it('builds a finding reference without sending a chat request', () => {
    expect(securityFindingChatPath(42, 'Open SSH port')).toBe(
      '/ai/chat?finding=42&findingTitle=Open+SSH+port',
    );
  });

  it('omits an absent title and rejects an invalid id', () => {
    expect(securityFindingChatPath(42)).toBe('/ai/chat?finding=42');
    expect(securityFindingChatPath(0, 'ignored')).toBe('/ai/chat');
    expect(securityFindingChatPath(-1, 'ignored')).toBe('/ai/chat');
  });
});
