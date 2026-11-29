import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import MessageAttachments from './MessageAttachments';
import type { AiChatAttachment } from '../../types';

vi.mock('./AttachmentPreview', () => ({ default: ({ attachment, onClose }: { attachment: AiChatAttachment; onClose: () => void }) =>
  <div role="dialog" data-attachment-id={attachment.id}><button onClick={onClose}>Close preview</button></div> }));
afterEach(cleanup);
const attachment = (id: string, sessionId: string | null = 'session'): AiChatAttachment => ({ id, name: 'password=filename-secret.log',
  mediaType: 'text/plain', sizeBytes: 10, sessionId, messageId: 1, parseStatus: 'TEXT_EXTRACTED', createdAt: '' });

describe('message attachment references', () => {
  it.each([null, 'session'])('shows optimistic/history metadata with a masked filename and opens its opaque id (%s)', sessionId => {
    const data = { ...attachment('opaque', sessionId), text: 'token=inline-secret' };
    render(<MessageAttachments sessionId="session" attachments={[data]} />);
    expect(document.body.innerHTML).not.toContain('filename-secret');
    expect(document.body.innerHTML).not.toContain('inline-secret');
    fireEvent.click(screen.getByRole('button', { name: 'password=***' }));
    expect(screen.getByRole('dialog').getAttribute('data-attachment-id')).toBe('opaque');
    fireEvent.click(screen.getByRole('button', { name: 'Close preview' }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(data.name).toBe('password=filename-secret.log');
  });
  it('closes preview on session change, metadata removal and when the component unmounts', () => {
    const data = attachment('opaque', null);
    const view = render(<MessageAttachments sessionId="first" attachments={[data]} />);
    fireEvent.click(screen.getByRole('button', { name: 'password=***' }));
    view.rerender(<MessageAttachments sessionId="second" attachments={[data]} />);
    expect(screen.queryByRole('dialog')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'password=***' }));
    view.rerender(<MessageAttachments sessionId="second" attachments={[]} />);
    expect(screen.queryByRole('dialog')).toBeNull();
    view.unmount();
    expect(screen.queryByRole('button')).toBeNull();
  });
  it('does not expose metadata associated with another session', () => {
    render(<MessageAttachments sessionId="other" attachments={[attachment('opaque')]} />);
    expect(screen.queryByRole('button')).toBeNull();
  });
});
