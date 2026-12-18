import { describe, expect, it } from 'vitest';
import { chatTitle, maskChatSecrets } from './chatDisplay';

it('localizes only pending titles and preserves authored or legacy titles', () => {
  expect(chatTitle({ title: 'stored value', titlePending: true }, 'Untitled')).toBe('Untitled');
  expect(chatTitle({ title: 'New chat', titlePending: false }, 'Untitled')).toBe('New chat');
  expect(chatTitle({ title: 'New chat' }, 'Untitled')).toBe('New chat');
  expect(chatTitle({ title: 'token=secret' }, 'Untitled')).toBe('token=***');
});

describe('maskChatSecrets display-only masking', () => {
  it.each([
    ['password=hunter2', 'password=***'],
    ['password=a*b**c', 'password=***'],
    ['private_key="secret material"', 'private_key=***'],
    ['密码：测试口令', '密码：***'],
    ['{"password":"with spaces","token":"abc"}', '{"password":***,"token":***}'],
    ["access_token='with spaces'", 'access_token=***'],
    ['**password**: secret', '**password**: ***'],
    ['Authorization: Bearer abc.def', 'Authorization: Bearer ***'],
    ['ssh://root:secret@example.test:22/home', 'ssh://***:***@example.test:22/home'],
    ['api_key=secret; host=example.test', 'api_key=***; host=example.test'],
    ['sk-abcdefghijklmnopqrstuvwxyz', '***'],
  ])('masks %s', (input, expected) => expect(maskChatSecrets(input)).toBe(expected));

  it.each(['RSA PRIVATE KEY', 'OPENSSH PRIVATE KEY', 'EC PRIVATE KEY', 'PRIVATE KEY'])(
    'masks complete and partial %s blocks', kind => {
      expect(maskChatSecrets(`before\n-----BEGIN ${kind}-----\nsecret\n-----END ${kind}-----\nafter`)).toBe('before\n[***]\nafter');
      expect(maskChatSecrets(`-----BEGIN ${kind}-----\nsecret`)).toBe('[***]');
    },
  );

  it('preserves non-secret text and does not mutate source data', () => {
    const message = { content: 'password=original' };
    maskChatSecrets(message.content);
    expect(message.content).toBe('password=original');
    expect(maskChatSecrets('检查主机 example.test\nUse tokens carefully.')).toBe('检查主机 example.test\nUse tokens carefully.');
  });
});
