import { beforeEach, describe, expect, it, vi } from 'vitest';
import request from '../../../api/request';
import { recoverHostBatchConfirmation } from '../../../api/hostBatchOperations';

vi.mock('../../../api/request', () => ({ default: { get: vi.fn(), post: vi.fn() } }));

const id = 'approval-id';
const path = `/v1/host/batch-operations/${id}`;
const receipt = (status: string) => ({ code: 200, data: { id, targets: [{ status }] } });

beforeEach(() => vi.resetAllMocks());

describe('batch approval recovery', () => {
  it('reads an existing approval and does not dispatch accepted, unknown, or held targets', async () => {
    vi.mocked(request.get).mockResolvedValue({
      code: 200, data: { id, targets: [{ status: 'ACCEPTED' }, { status: 'UNKNOWN' }, { status: 'HELD' }] },
    });
    const response = await recoverHostBatchConfirmation(id, true);
    expect(response.data?.id).toBe(id);
    expect(request.get).toHaveBeenCalledExactlyOnceWith(path);
    expect(request.post).not.toHaveBeenCalled();
  });

  it('replays confirmation by the same ID only after reading receipt progress', async () => {
    vi.mocked(request.get).mockResolvedValue(receipt('PENDING'));
    vi.mocked(request.post).mockResolvedValue(receipt('ACCEPTED'));
    expect((await recoverHostBatchConfirmation(id)).data?.targets[0].status).toBe('ACCEPTED');
    expect(request.get).toHaveBeenCalledBefore(vi.mocked(request.post));
    expect(request.post).toHaveBeenCalledExactlyOnceWith(`${path}/confirm`, undefined, { timeout: 180_000 });
  });

  it('replays a missing receipt only when recovering an explicitly granted approval', async () => {
    vi.mocked(request.get).mockResolvedValue({ code: 404, errorCode: 'BATCH_NOT_FOUND', data: null });
    vi.mocked(request.post).mockResolvedValue(receipt('PENDING'));
    expect((await recoverHostBatchConfirmation(id)).code).toBe(404);
    expect(request.post).not.toHaveBeenCalled();
    expect((await recoverHostBatchConfirmation(id, true)).code).toBe(200);
    expect(request.post).toHaveBeenCalledExactlyOnceWith(`${path}/confirm`, undefined, { timeout: 180_000 });
  });
});
