import { afterEach, describe, expect, it, vi } from 'vitest';
import { newIdempotencyKey } from './idempotencyKey';

afterEach(() => vi.unstubAllGlobals());
describe('newIdempotencyKey', () => {
  it('uses native randomUUID when available', () => {
    const randomUUID = vi.fn(() => 'native');
    vi.stubGlobal('crypto', { randomUUID });
    expect(newIdempotencyKey()).toBe('native');
    expect(randomUUID).toHaveBeenCalledOnce();
  });
  it('uses secure random bytes on HTTP without randomUUID', () => {
    const getRandomValues = vi.fn((bytes: Uint8Array) => { bytes.fill(0xab); return bytes; });
    vi.stubGlobal('crypto', { getRandomValues });
    expect(newIdempotencyKey()).toBe('abababab-abab-4bab-abab-abababababab');
    expect(getRandomValues).toHaveBeenCalledOnce();
  });
});
