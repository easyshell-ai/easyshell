import { expect, it } from 'vitest';
import { validTargetAddress } from './targetAddress';

it.each([
  ' Example.COM ', 'db-01', 'a.b', '192.0.2.1', '127.1', '::1', '2001:db8::1',
  '2001:db8:1:2:3:4:5:6', 'fe80::1%2', `${'a'.repeat(62)}.b`,
])('accepts a provisioning target: %s', address => {
  expect(validTargetAddress(address)).toBe(true);
});

it.each([
  ' ', 'a..b', '-bad.example', 'bad-.example', '999.999.999.999', 'bad host', '[::1]', '2001:::1',
  '2001:db8::1]:22', '::ffff:192.0.2.1', 'db:22', 'db/path', 'https://db', 'host.', '1.2.3.256',
  'a'.repeat(64), `${'a'.repeat(63)}.b`,
])('rejects a malformed provisioning target: %s', address => {
  expect(validTargetAddress(address)).toBe(false);
});
