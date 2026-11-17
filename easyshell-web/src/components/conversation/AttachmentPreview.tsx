import { useEffect, useState } from 'react';
import { Alert, Modal, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { getChatAttachment } from '../../api/chatAttachments';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { AiChatAttachment } from '../../types';
import { maskChatSecrets } from '../../utils/chatDisplay';

export default function AttachmentPreview({ attachment, onClose }: {
  attachment: AiChatAttachment | null;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const [result, setResult] = useState<{ id: string; epoch: number; data?: AiChatAttachment; failed?: boolean } | null>(null);
  const [epoch, setEpoch] = useState(getSessionEpoch);
  useEffect(() => subscribeSessionEpoch(() => { setEpoch(getSessionEpoch()); setResult(null); onClose(); }), [onClose]);
  useEffect(() => {
    if (!attachment) return;
    const controller = new AbortController();
    const snapshot = getSessionEpoch();
    const valid = () => !controller.signal.aborted && snapshot === getSessionEpoch();
    void getChatAttachment(attachment.id, controller.signal).then(response => {
      if (!valid()) return;
      if (response.code !== 200 || response.data?.id !== attachment.id) throw new Error('Preview unavailable');
      setResult({ id: attachment.id, epoch: snapshot, data: response.data });
    }).catch(() => { if (valid()) setResult({ id: attachment.id, epoch: snapshot, failed: true }); });
    return () => controller.abort();
  }, [attachment, epoch]);
  const current = result?.id === attachment?.id && result?.epoch === epoch ? result : null;
  return <Modal open={!!attachment} title={attachment ? maskChatSecrets(attachment.name) : undefined} onCancel={onClose} footer={null} destroyOnHidden>
    {current?.failed ? <Alert type="error" title={t('chat.attachments.previewFailed')} /> : !current?.data ? <Spin /> : <>
      {current.data.truncated && <Alert type="info" title={t('chat.attachments.truncated')} />}
      <pre style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', maxHeight: 400, overflow: 'auto' }}>{maskChatSecrets(current.data.text ?? '')}</pre>
    </>}
  </Modal>;
}
