import { afterEach, describe, expect, it } from 'vitest';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import request from './request';
import { getChatAttachment, uploadChatAttachment, uploadPreview, validateChatAttachment } from './chatAttachments';

const originalAdapter = request.defaults.adapter;
afterEach(() => { request.defaults.adapter = originalAdapter; });

describe('attachment API contract', () => {
  it.each(['application/pdf', 'text/plain', 'image/png'])('reuses %s without inventing legacy extraction metadata', mediaType => {
    const file = { id: 'upload', name: 'example', mediaType, sizeBytes: 20, inUse: true, createdAt: '' };
    expect(uploadPreview(file).parseStatus).toBeUndefined();
    const receipt = { parseStatus: 'NO_TEXT', extractionCoverage: 'PAGE_LIMIT', textPages: 3, totalPages: 8 } as const;
    expect(uploadPreview({ ...file, ...receipt })).toMatchObject({ ...receipt, sessionId: null, messageId: null });
  });

  it('posts multipart file/sessionId once and reads preview with an encoded opaque id', async () => {
    const calls: InternalAxiosRequestConfig[] = [];
    request.defaults.adapter = (async config => {
      calls.push(config);
      return { status: 200, statusText: 'OK', headers: {}, config, data: { code: 200, data: { id: 'opaque' } } };
    }) satisfies AxiosAdapter;
    const file = new File(['hello'], 'hello.txt', { type: 'text/plain' });
    const controller = new AbortController();
    await uploadChatAttachment(file, 'session', controller.signal);
    expect(calls[0].method).toBe('post');
    expect(calls[0].url).toBe('/v1/ai/chat/attachments');
    expect(calls[0].data).toBeInstanceOf(FormData);
    expect(calls[0].data.get('file').name).toBe('hello.txt');
    expect(calls[0].data.get('sessionId')).toBe('session');
    expect(calls[0].signal).toBe(controller.signal);
    await getChatAttachment('opaque/id');
    expect(calls.map(call => [call.method, call.url])).toEqual([
      ['post', '/v1/ai/chat/attachments'], ['get', '/v1/ai/chat/attachments/opaque%2Fid'],
    ]);
  });

  it('does not retry failed uploads', async () => {
    let attempts = 0;
    request.defaults.adapter = async () => { attempts++; throw new Error('offline'); };
    await expect(uploadChatAttachment(new File(['x'], 'a.txt'))).rejects.toThrow('offline');
    expect(attempts).toBe(1);
  });

  it('accepts supported extensions at the exact size limit and refuses disguised images', () => {
    for (const extension of ['txt', 'log', 'json', 'yaml', 'yml', 'md', 'markdown']) {
      expect(validateChatAttachment(new File(['x'], `a.${extension}`))).toBeUndefined();
    }
    expect(validateChatAttachment(new File([new Uint8Array(1024 * 1024)], 'limit.txt'))).toBeUndefined();
    expect(validateChatAttachment(new File(['x'], 'image.txt', { type: 'image/png' }))).toBe('unsupported');
    expect(validateChatAttachment(new File([], 'empty.txt'))).toBe('empty');
  });

  it('accepts uploaded SSH private-key files without trusting their declared type', () => {
    for (const name of ['deploy.pem', 'deploy.key', 'id_rsa', 'id_ed25519', 'id_ecdsa', 'id_dsa']) {
      expect(validateChatAttachment(new File(['-----BEGIN PRIVATE KEY-----'], name,
        { type: 'application/x-pem-file' }))).toBeUndefined();
    }
  });
});
