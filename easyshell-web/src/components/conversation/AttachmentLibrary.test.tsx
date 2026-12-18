import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { deleteUnusedUpload, listMyUploads, type LibraryUpload, type UploadPage } from '../../api/chatAttachments';
import { clearSession } from '../../api/request';
import type { ApiResponse } from '../../types';
import AttachmentLibrary from './AttachmentLibrary';

vi.mock('../../api/chatAttachments', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/chatAttachments')>(),
  listMyUploads: vi.fn(), deleteUnusedUpload: vi.fn(),
}));
vi.mock('react-i18next', () => ({ useTranslation: () => ({
  i18n: { language: 'en-US' },
  t: (key: string, options?: { count: number }) => options ? `Files: ${options.count}` : key,
}) }));

const list = vi.mocked(listMyUploads);
const upload = (id: string, inUse = false): LibraryUpload => ({
  id, name: `${id}.txt`, inUse, sizeBytes: 1024, mediaType: 'text/plain', createdAt: '2026-12-01T10:00:00Z',
});
const page = (items: LibraryUpload[], total = items.length): ApiResponse<UploadPage> => ({
  code: 200, message: '', data: { items, matches: total, total, totalBytes: total * 1024 },
});
function delayNextPage() {
  let resolve!: (value: ApiResponse<UploadPage>) => void;
  list.mockReturnValueOnce(new Promise(done => { resolve = done; }));
  return resolve;
}
function showLibrary(picker?: React.ComponentProps<typeof AttachmentLibrary>['picker']) {
  render(<ConfigProvider theme={{ token: { motion: false } }}><AttachmentLibrary picker={picker} /></ConfigProvider>);
}

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.resetAllMocks();
});

describe('personal attachment library', () => {
  it('describes extraction limits in the picker and keeps the original selectable', async () => {
    const onAdd = vi.fn();
    const limited: LibraryUpload = { ...upload('limited'), parseStatus: 'SIZE_LIMIT', extractionCoverage: 'NONE' };
    list.mockResolvedValueOnce(page([limited, { ...upload('legacy'), mediaType: 'image/png' }]));
    showLibrary({ remaining: 1, attached: [], onAdd });
    const checkbox = await screen.findByRole('checkbox', { name: limited.name, description: 'chat.attachments.sizeLimit' });
    expect(screen.getByText('chat.attachments.unverified')).toBeTruthy();
    fireEvent.click(checkbox);
    fireEvent.click(screen.getByRole('button', { name: /common.add/ }));
    expect(onAdd).toHaveBeenCalledWith([limited]);
  });

  it('keeps the latest search results when an older search finishes last', async () => {
    list.mockResolvedValueOnce(page([upload('initial')]));
    const finishOld = delayNextPage();
    list.mockResolvedValueOnce(page([upload('current')]));
    showLibrary();
    await screen.findByText('initial.txt');
    const search = screen.getByRole('textbox', { name: 'Search filenames' });
    fireEvent.change(search, { target: { value: 'old' } });
    expect(screen.queryByText('initial.txt')).toBeNull();
    await waitFor(() => expect(list).toHaveBeenCalledWith('old', 0, 10, expect.any(AbortSignal)));
    fireEvent.change(search, { target: { value: ' current ' } });
    await screen.findByText('current.txt');
    expect(list).toHaveBeenLastCalledWith('current', 0, 10, expect.any(AbortSignal));
    await act(async () => finishOld(page([upload('old'), upload('older')])));
    expect(screen.queryByText('old.txt')).toBeNull();
    expect(screen.getByText('current.txt')).toBeTruthy();
    expect(screen.getByRole('status').textContent).toBe('Files: 1');
  });

  it('drops the previous account’s selection, search and late response on a session change', async () => {
    const onAdd = vi.fn();
    const current = upload('current');
    list.mockResolvedValueOnce(page([upload('private')]));
    const finishOld = delayNextPage();
    list.mockResolvedValueOnce(page([current]));
    showLibrary({ remaining: 1, attached: [], onAdd });
    fireEvent.click(await screen.findByRole('checkbox', { name: 'private.txt' }));
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'private' } });
    await waitFor(() => expect(list).toHaveBeenCalledWith('private', 0, 10, expect.any(AbortSignal)));
    act(() => clearSession());
    expect(screen.getByRole('textbox')).toMatchObject({ value: '' });
    expect(screen.getByRole('button', { name: /common.add/ })).toMatchObject({ disabled: true });
    await screen.findByText(current.name);
    await act(async () => finishOld(page([upload('private')])));
    expect(screen.queryByText('private.txt')).toBeNull();
    fireEvent.click(screen.getByRole('checkbox', { name: current.name }));
    fireEvent.click(screen.getByRole('button', { name: /common.add/ }));
    expect(onAdd).toHaveBeenCalledExactlyOnceWith([current]);
  });

  it('keeps selections across pages and caps new files at the remaining slots', async () => {
    vi.stubGlobal('matchMedia', () => ({ matches: false, addListener() {}, removeListener() {},
      addEventListener() {}, removeEventListener() {} }));
    const files = Array.from({ length: 12 }, (_, index) => upload(`file-${index}`, index === 1));
    list.mockImplementation(async (_, index, limit) => page(files.slice(index * limit, (index + 1) * limit), files.length));
    const onAdd = vi.fn();
    showLibrary({ remaining: 2, attached: [files[0].id], onAdd });
    expect(await screen.findByRole('checkbox', { name: files[0].name })).toMatchObject({ checked: true, disabled: true });
    fireEvent.click(screen.getByRole('checkbox', { name: files[1].name }));
    fireEvent.click(screen.getByRole('button', { name: 'Next Page' }));
    fireEvent.click(await screen.findByRole('checkbox', { name: files[10].name }));
    expect(list).toHaveBeenLastCalledWith('', 1, 10, expect.any(AbortSignal));
    const last = screen.getByRole('checkbox', { name: files[11].name });
    expect(last).toMatchObject({ checked: false, disabled: true });
    fireEvent.click(screen.getByRole('checkbox', { name: files[10].name }));
    expect(last).toMatchObject({ disabled: false });
    fireEvent.click(last);
    fireEvent.click(screen.getByRole('button', { name: /common.add/ }));
    expect(onAdd).toHaveBeenCalledExactlyOnceWith([files[1], files[11]]);
  });

  it('protects referenced files and refreshes usage after confirmed deletion of an unused upload', async () => {
    vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
    const used = upload('referenced', true);
    const unused = upload('unused');
    list.mockResolvedValueOnce(page([used, unused])).mockResolvedValueOnce(page([used]));
    vi.mocked(deleteUnusedUpload).mockResolvedValueOnce({ code: 200, message: '', data: undefined });
    showLibrary();
    await screen.findByText(used.name);
    expect(screen.getByText(/In use in chat/)).toBeTruthy();
    expect(screen.queryByRole('button', { name: `common.delete ${used.name}` })).toBeNull();
    expect(screen.getByRole('status').textContent).toBe('Files: 2');
    expect(screen.getByText('2 KiB')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: `common.delete ${unused.name}` }));
    const confirm = await screen.findByRole('button', { name: 'common.delete' });
    expect(deleteUnusedUpload).not.toHaveBeenCalled();
    fireEvent.click(confirm);
    await screen.findByText('Files: 1');
    expect(deleteUnusedUpload).toHaveBeenCalledExactlyOnceWith(unused.id);
    expect(list).toHaveBeenCalledTimes(2);
    expect(screen.getByText('1 KiB')).toBeTruthy();
    expect(screen.getByText(used.name)).toBeTruthy();
    expect(screen.queryByText(unused.name)).toBeNull();
  });
});
