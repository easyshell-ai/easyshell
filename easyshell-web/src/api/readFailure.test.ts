import { describe, expect, it } from 'vitest';
import { readFailure } from './readFailure';

describe('read failure precedence', () => {
  it.each([
    [{ response: { status: 503, data: { code: 403 } } }, 'denied'],
    [{ response: { status: 401, data: { code: 200 } } }, 'denied'],
    [{ code: 503, errorCode: 'NOT_FOUND' }, 'missing'],
    [{ code: 'ERR_NETWORK', response: { status: 410 } }, 'missing'],
    [{ response: { status: 503, data: { code: 409 } } }, 'invalid'],
    [{ response: { status: 429, data: { code: 429 } } }, 'temporary'],
    [{ code: 'ETIMEDOUT' }, 'temporary'],
    [{ code: 'ERR_CANCELED' }, 'invalid'],
    [new Error('ERR_NETWORK'), 'invalid'],
  ] as const)('classifies %o as %s', (error, expected) => {
    expect(readFailure(error)).toBe(expected);
  });
});
