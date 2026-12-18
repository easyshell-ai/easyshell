import { act, cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import AttachmentPreview from './AttachmentPreview';
import { getChatAttachment, getChatAttachmentBlob } from '../../api/chatAttachments';
import type { AiChatAttachment } from '../../types';

vi.mock('../../api/chatAttachments', () => ({ getChatAttachment: vi.fn(), getChatAttachmentBlob: vi.fn(),
  isImageAttachment: (attachment: { mediaType?: string }) => !!attachment.mediaType?.startsWith('image/') }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string, pages?: { textPages: number; totalPages: number }) =>
  pages ? `${key}: ${pages.textPages}/${pages.totalPages}` : key }) }));
vi.mock('antd', () => ({ Modal: ({ open, children }: { open: boolean; children: React.ReactNode }) => open ? <div>{children}</div> : null,
  Alert: ({ title }: { title: string }) => <div>{title}</div>, Spin: () => <div>Loading</div> }));
afterEach(() => { cleanup(); vi.clearAllMocks(); vi.unstubAllGlobals(); });
const attachment = (id: string): AiChatAttachment => ({ id, name: 'log.txt', mediaType: 'text/plain', sizeBytes: 5,
  sessionId: null, messageId: null, parseStatus: 'TEXT_EXTRACTED', createdAt: '' });

describe('text attachment preview', () => {
  it('renders server preview as literal text and reports truncation', async () => {
    vi.mocked(getChatAttachment).mockResolvedValue({ code: 200, data: { ...attachment('a'), text: '<img src=x onerror=alert(1)>', truncated: true } } as never);
    const view = render(<AttachmentPreview attachment={attachment('a')} onClose={() => {}} />);
    await screen.findByText('<img src=x onerror=alert(1)>');
    expect(view.container.querySelector('img')).toBeNull();
    expect(screen.getByRole('status').textContent).toBe('chat.attachments.unverified');
    expect(screen.getByText('chat.attachments.truncated')).toBeTruthy();
  });
  it.each([
    ['TEXT_EXTRACTED', 'COMPLETE', 7, true, 'textExtracted', 'complete'],
    ['NO_TEXT', 'PAGE_LIMIT', 2, false, 'noText', 'pageLimit'],
    ['TEXT_EXTRACTED', 'CHAR_LIMIT', 7, false, 'textExtracted', 'charLimit'],
    ['TEXT_EXTRACTED', 'PAGE_LIMIT', 4, true, 'textExtracted', 'pageLimit'],
  ] as const)('shows the authoritative %s / %s outcome independently of preview clipping', async (parseStatus, extractionCoverage, textPages, truncated, status, coverage) => {
    const data = { ...attachment('file'), parseStatus, extractionCoverage, textPages, totalPages: 7, truncated,
      text: parseStatus === 'TEXT_EXTRACTED' ? 'sample' : '' };
    vi.mocked(getChatAttachment).mockResolvedValueOnce({ code: 200, message: '', data });
    render(<AttachmentPreview attachment={{ ...attachment('file'), parseStatus: 'TIMEOUT' }} onClose={() => {}} />);
    expect((await screen.findByRole('status')).textContent).toBe(
      `chat.attachments.${status} · chat.attachments.${coverage} · chat.attachments.pages: ${textPages}/7`);
    expect(!!screen.queryByText('chat.attachments.truncated')).toBe(truncated);
    expect(getChatAttachmentBlob).not.toHaveBeenCalled();
  });
  it.each([undefined, 'UNAVAILABLE', 'TEXT_EXTRACTED', 'OTHER'])('does not present unknown coverage as successful extraction (%s)', async parseStatus => {
    const data = { ...attachment('file'), parseStatus, extractionCoverage: 'UNKNOWN' as const, text: '' };
    vi.mocked(getChatAttachment).mockResolvedValueOnce({ code: 200, message: '', data });
    render(<AttachmentPreview attachment={attachment('file')} onClose={() => {}} />);
    expect((await screen.findByRole('status')).textContent).toBe('chat.attachments.unverified');
    expect(screen.queryByText('chat.attachments.truncated')).toBeNull();
  });
  it('aborts old reads and ignores their late response after changing attachments', async () => {
    let resolve!: (value: unknown) => void;
    vi.mocked(getChatAttachment).mockReturnValueOnce(new Promise(done => { resolve = done; }) as never)
      .mockResolvedValueOnce({ code: 200, data: { ...attachment('b'), text: 'current' } } as never);
    const view = render(<AttachmentPreview attachment={attachment('a')} onClose={() => {}} />);
    const signal = vi.mocked(getChatAttachment).mock.calls[0][1];
    view.rerender(<AttachmentPreview attachment={attachment('b')} onClose={() => {}} />);
    await screen.findByText('current');
    await act(async () => resolve({ code: 200, data: { ...attachment('a'), text: 'stale' } }));
    expect(signal?.aborted).toBe(true);
    expect(screen.queryByText('stale')).toBeNull();
  });
  it('discards late image bytes and revokes only the URL owned by the active preview', async () => {
    const createObjectURL = vi.fn(() => 'blob:current');
    const revokeObjectURL = vi.fn();
    vi.stubGlobal('URL', Object.assign(class extends URL {}, { createObjectURL, revokeObjectURL }));
    const image = (id: string) => ({ ...attachment(id), mediaType: 'image/png', name: `${id}.png` });
    vi.mocked(getChatAttachment).mockImplementation(async id => ({ code: 200, message: 'ok', data: image(id) }));
    let finish!: (blob: Blob) => void;
    vi.mocked(getChatAttachmentBlob).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce(new Blob(['current']));
    const view = render(<AttachmentPreview attachment={image('old')} onClose={() => {}} />);
    await act(async () => {});
    view.rerender(<AttachmentPreview attachment={image('current')} onClose={() => {}} />);
    await screen.findByRole('img', { name: 'current.png' });
    expect(screen.getByRole('status').textContent).toBe('chat.attachments.unverified');
    await act(async () => finish(new Blob(['old'])));
    expect(createObjectURL).toHaveBeenCalledTimes(1);
    expect(vi.mocked(getChatAttachmentBlob).mock.calls[0][1]?.aborted).toBe(true);
    view.rerender(<AttachmentPreview attachment={image('current')} onClose={() => {}} />);
    expect(getChatAttachment).toHaveBeenCalledTimes(2);
    view.unmount();
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:current');
  });
  it('shows read failure without exposing transport details', async () => {
    vi.mocked(getChatAttachment).mockRejectedValue(new Error('/private/internal/path'));
    render(<AttachmentPreview attachment={attachment('a')} onClose={() => {}} />);
    await screen.findByText('chat.attachments.previewFailed');
    expect(screen.queryByText('/private/internal/path')).toBeNull();
  });
  it('masks secrets in authoritative preview text without changing the response', async () => {
    const data = { ...attachment('a'), text: 'password=preview-secret\nAuthorization: Bearer bearer-secret' };
    vi.mocked(getChatAttachment).mockResolvedValue({ code: 200, data } as never);
    render(<AttachmentPreview attachment={{ ...attachment('a'), name: 'token=filename-secret.log' }} onClose={() => {}} />);
    await screen.findByText(/password=\*\*\*/);
    expect(document.body.innerHTML).not.toContain('preview-secret');
    expect(document.body.innerHTML).not.toContain('bearer-secret');
    expect(document.body.innerHTML).not.toContain('filename-secret');
    expect(data.text).toContain('preview-secret');
  });
});
