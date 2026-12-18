import { useEffect, useState, useSyncExternalStore } from 'react';
import { Alert, Modal, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { getChatAttachment, getChatAttachmentBlob, isImageAttachment } from '../../api/chatAttachments';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { AiChatAttachment } from '../../types';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { extractionSummary } from './attachmentExtraction';

export default function AttachmentPreview({ attachment, onClose }: {
  attachment: AiChatAttachment | null;
  onClose: () => void;
}) {
  useEffect(() => subscribeSessionEpoch(onClose), [onClose]);
  return <Modal open={!!attachment} title={attachment ? maskChatSecrets(attachment.name) : undefined} onCancel={onClose} footer={null} destroyOnHidden>
    {attachment && <PreviewContent key={attachment.id} id={attachment.id} />}
  </Modal>;
}

function PreviewContent({ id }: { id: string }) {
  const { t } = useTranslation();
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const [opened] = useState(getSessionEpoch);
  const [result, setResult] = useState<{ data: AiChatAttachment; imageUrl?: string } | null>();
  useEffect(() => {
    if (opened !== epoch) return;
    const controller = new AbortController();
    let url: string | undefined;
    const valid = () => !controller.signal.aborted && opened === getSessionEpoch();
    void getChatAttachment(id, controller.signal).then(async response => {
      if (!valid()) return;
      const data = response.data;
      if (response.code !== 200 || data?.id !== id) throw new Error('Preview unavailable');
      if (isImageAttachment(data)) {
        const blob = await getChatAttachmentBlob(id, controller.signal);
        if (!valid()) return;
        url = URL.createObjectURL(blob);
      }
      setResult({ data, imageUrl: url });
    }).catch(() => { if (valid()) setResult(null); });
    return () => { controller.abort(); if (url) URL.revokeObjectURL(url); };
  }, [epoch, id, opened]);
  if (epoch !== opened || result === undefined) return <Spin />;
  if (!result) return <Alert type="error" title={t('chat.attachments.previewFailed')} />;
  const { data, imageUrl } = result;
  return <>
    <div role="status" style={{ overflowWrap: 'anywhere', marginBlockEnd: 8 }}>{extractionSummary(t, data)}</div>
    {data.truncated === true && <Alert type="info" title={t('chat.attachments.truncated')} />}
    {imageUrl ? <img src={imageUrl} alt={maskChatSecrets(data.name)} style={{ maxWidth: '100%', maxHeight: 480, display: 'block', margin: '0 auto' }} />
      : data.text && <pre style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', maxHeight: 400, overflow: 'auto' }}>{maskChatSecrets(data.text)}</pre>}
  </>;
}
