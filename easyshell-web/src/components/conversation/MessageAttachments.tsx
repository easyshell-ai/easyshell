import { useCallback, useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from 'antd';
import { PaperClipOutlined } from '@ant-design/icons';
import type { AiChatAttachment } from '../../types';
import { maskChatSecrets } from '../../utils/chatDisplay';
import AttachmentPreview from './AttachmentPreview';
import { extractionSummary } from './attachmentExtraction';

interface MessageAttachmentsProps {
  attachments?: AiChatAttachment[];
  sessionId: string;
}

function AttachmentList({ attachments = [], sessionId }: MessageAttachmentsProps) {
  const { t } = useTranslation();
  const listId = useId();
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const closePreview = useCallback(() => setSelectedId(null), []);
  // Preview reads the authoritative text via GET; history and optimistic text are never rendered here.
  const available = attachments.filter(item => !item.sessionId || item.sessionId === sessionId);
  const selected = available.find(item => item.id === selectedId) ?? null;
  if (!available.length) return null;
  return <>
    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginTop: 8 }}>
      {available.map(attachment => <div key={attachment.id} style={{ minWidth: 0, overflowWrap: 'anywhere' }}>
        <Button size="small" icon={<PaperClipOutlined aria-hidden="true" />} aria-describedby={`${listId}-${attachment.id}`}
          style={{ maxWidth: '100%', height: 'auto', whiteSpace: 'normal', overflowWrap: 'anywhere', textAlign: 'start' }}
          onClick={() => setSelectedId(attachment.id)}>{maskChatSecrets(attachment.name)}</Button>
        <div id={`${listId}-${attachment.id}`} style={{ fontSize: '0.875em' }}>{extractionSummary(t, attachment)}</div>
      </div>)}
    </div>
    {selected && <AttachmentPreview key={selected.id} attachment={selected} onClose={closePreview} />}
  </>;
}

/** Reusable for main conversation and child history. A session change closes its preview. */
export default function MessageAttachments(props: MessageAttachmentsProps) {
  return <AttachmentList key={props.sessionId} {...props} />;
}
