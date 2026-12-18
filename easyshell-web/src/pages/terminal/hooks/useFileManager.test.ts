import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useFileManager } from './useFileManager';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), delete: vi.fn() }));
vi.mock('../../../api/request', () => ({ default: api }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

function pendingRead() {
  let resolve!: (response: unknown) => void;
  const pending = new Promise(done => { resolve = done; });
  api.get.mockReturnValueOnce(pending);
  return (name: string) => resolve({ code: 200, data: [{ name }] });
}

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

describe('file request ownership', () => {
  it('only accepts the latest navigation, including when a canceled request still resolves', async () => {
    const { result, unmount } = renderHook(() => useFileManager('agent'));
    const first = pendingRead();
    const second = pendingRead();
    act(() => {
      void result.current.navigate('/old');
      void result.current.navigate('/current');
    });
    expect(api.get.mock.calls[0][1].signal.aborted).toBe(true);
    await act(async () => { second('latest'); });
    await act(async () => { first('stale'); });
    expect(result.current.currentPath).toBe('/current');
    expect(result.current.files.map(file => file.name)).toEqual(['latest']);
    const last = pendingRead();
    act(() => { void result.current.refresh(); });
    unmount();
    expect(api.get.mock.calls[2][1].signal.aborted).toBe(true);
    await act(async () => { last('disposed'); });
  });

  it('rejects old mutations and confirmations after leaving and returning to the same path', async () => {
    const { result } = renderHook(() => useFileManager('agent'));
    let finish!: (response: unknown) => void;
    api.post.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    const original = result.current;
    const operation = original.mkdir('folder');
    api.get.mockResolvedValue({ code: 200, data: [] });
    await act(() => result.current.navigate('/other'));
    await act(() => result.current.navigate('/'));
    await act(async () => {
      finish({ code: 200 });
      await operation;
      await original.remove('/file');
    });
    expect(api.get).toHaveBeenCalledTimes(2);
    expect(api.delete).not.toHaveBeenCalled();
  });
});
