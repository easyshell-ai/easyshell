import { afterEach, expect, it, vi } from 'vitest';
import { generateScript } from './script';
import { clearSession } from './request';

vi.mock('../i18n', () => ({ default: { language: 'en-US' } }));
afterEach(() => vi.unstubAllGlobals());

const request = { prompt: 'fixture', os: 'ubuntu', scriptType: 'bash', language: 'en-US' };
const result = { name: 'Name', description: 'Description', content: '  [ "a:b" ]\r\n\t# ===CHANGE_SUMMARY=== ✨\n\n', summary: '' };
const done = { type: 'DONE', result };
const failed = { type: 'ERROR', errorCode: 'SCRIPT_GENERATION_FAILED' };
const frame = (event: unknown) => `data: ${JSON.stringify(event)}\n\n`;
const headers = { 'Content-Type': 'text/event-stream;charset=UTF-8' };
const encode = (text: string) => new TextEncoder().encode(text);

function start(response: Response, existingScript?: string) {
  const fetch = vi.fn().mockResolvedValue(response);
  vi.stubGlobal('fetch', fetch);
  const terminal = vi.fn<Parameters<typeof generateScript>[1]>();
  const controller = generateScript({ ...request, existingScript }, terminal);
  return { controller, terminal, fetch };
}

async function settle() {
  await new Promise(resolve => setTimeout(resolve, 0));
}

it('waits for one complete transcript and preserves code across split UTF-8 and CRLF boundaries', async () => {
  let stream!: ReadableStreamDefaultController<Uint8Array>;
  const body = new ReadableStream<Uint8Array>({ start: controller => { stream = controller; } });
  const original = '  [ true ]\n\n';
  const event = { ...done, result: { ...result, summary: 'Updated' } };
  const { fetch, terminal } = start(new Response(body, { headers }), original);
  for (const byte of encode(`: heartbeat\r\n\r\n${frame(event).replaceAll('\n', '\r\n')}`)) {
    stream.enqueue(Uint8Array.of(byte));
  }
  await settle();
  expect(terminal).not.toHaveBeenCalled();
  stream.close();
  await settle();
  expect(terminal.mock.calls).toEqual([[event]]);
  expect(fetch).toHaveBeenCalledExactlyOnceWith('/api/v1/ai/script/generate', expect.objectContaining({
    method: 'POST', body: JSON.stringify({ ...request, existingScript: original }),
  }));
});

it('accepts a creation result at each limit without altering the script', async () => {
  const event = { ...done, result: {
    name: 'a'.repeat(128), description: 'b'.repeat(512), content: result.content.padEnd(20000, '\n'), summary: '',
  } };
  const { terminal } = start(new Response(frame(event), { headers }));
  await settle();
  expect(terminal.mock.calls).toEqual([[event]]);
});

it('rejects invalid UTF-8 instead of replacing script bytes', async () => {
  const wire = encode(frame(done));
  wire[wire.indexOf(0xe2)] = 0xff;
  const { terminal } = start(new Response(wire, { headers }));
  await settle();
  expect(terminal.mock.calls).toEqual([[failed]]);
});

it.each([
  ['empty', ''], ['only comments', ':wait\n\n'], ['unterminated frame', frame(done).slice(0, -1)],
  ['invalid JSON', 'data: {\n\n'], ['missing result', frame({ type: 'DONE' })],
  ['legacy stream', frame({ type: 'CONTENT', content: 'raw' }) + frame(done)],
  ['repeated result', frame(done) + frame(done)], ['late error', frame(done) + frame(failed)],
  ['early error', frame(failed) + frame(done)], ['failure', frame(failed)],
  ['trailing data', frame(done) + 'data:'], ['duplicate field', frame(done).replace('"name":', '"name":"old","name":')],
  ['extra field', frame({ ...done, content: 'raw' })], ['over budget', `:${'x'.repeat(200000)}\n\n${frame(done)}`],
  ['wrong result', frame({ ...done, result: null })], ['wrong creation summary', frame({ ...done, result: { ...result, summary: 'changes' } })],
  ['missing change summary', frame(done), 'original'], ['oversized change summary', frame({ ...done, result: { ...result, summary: 'a'.repeat(2001) } }), 'original'],
  ...[{ name: 'a'.repeat(129) }, { description: 'a'.repeat(513) }, { content: 'a'.repeat(20001) }, { content: '\ud800' },
    { content: ' ' }, { content: 'a\0b' }, { name: false }, { description: null }, { summary: undefined }, { unexpected: 42 }]
    .map(patch => [`bad ${Object.keys(patch)[0]}`, frame({ ...done, result: { ...result, ...patch } })]),
])('fails closed: %s', async (_, text, existing) => {
  const { terminal } = start(new Response(text, { headers }), existing);
  await settle();
  expect(terminal.mock.calls).toEqual([[failed]]);
});

it.each([429, 500, 200])('discards non-SSE HTTP %i bodies without retrying', async status => {
  const { fetch, terminal } = start(new Response(frame(done), { status }));
  await settle();
  expect(terminal.mock.calls).toEqual([[status === 429 ? { type: 'RATE_LIMITED' } : failed]]);
  expect(fetch).toHaveBeenCalledOnce();
});

it.each(['disconnect', 'cancel', 'logout'])('withholds an otherwise valid result on %s before EOF', async action => {
  let stream!: ReadableStreamDefaultController<Uint8Array>;
  const cancel = vi.fn();
  const body = new ReadableStream<Uint8Array>({ start: controller => { stream = controller; }, cancel });
  const { controller, terminal } = start(new Response(body, { headers }));
  stream.enqueue(encode(frame(done)));
  await settle();
  expect(terminal).not.toHaveBeenCalled();
  if (action === 'disconnect') stream.error(new Error('disconnected'));
  else if (action === 'logout') clearSession();
  else controller.abort();
  await settle();
  if (action === 'disconnect') expect(terminal.mock.calls).toEqual([[failed]]);
  else {
    expect(terminal).not.toHaveBeenCalled();
    expect(cancel).toHaveBeenCalledOnce();
  }
});
