import { useState } from 'react';
import { Button, theme } from 'antd';
import { CloseOutlined, LoadingOutlined, PaperClipOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { PendingChatAttachment } from '../../../api/chatAttachments';
import AttachmentPreview from '../../../components/conversation/AttachmentPreview';
import { extractionSummary, imageReady } from '../../../components/conversation/attachmentExtraction';
import { maskChatSecrets } from '../../../utils/chatDisplay';

export default function ComposerAttachments({ attachments, onRemove }: {
  attachments: PendingChatAttachment[];
  onRemove?: (key: string) => void;
}) {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [previewId, setPreviewId] = useState<string>();
  const preview = previewId && attachments.find(item => item.attachment?.id === previewId)?.attachment;
  if (previewId && !preview) setPreviewId(undefined);
  return <>
    <div aria-live="polite" style={{ display: 'flex', flexWrap: 'wrap', gap: 8, padding: 8, maxHeight: '30dvh', overflowY: 'auto' }}>
      {attachments.map(item => {
        const name = maskChatSecrets(item.name);
        const descriptionId = `attachment-${item.key}`;
        return <div key={item.key} aria-atomic="true" style={{ border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius,
          padding: 4, minWidth: 0, maxWidth: '100%', overflowWrap: 'anywhere' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
            <Button type="text" size="small" disabled={item.status !== 'ready'} style={{ minWidth: 0, minHeight: 32 }}
              aria-describedby={descriptionId} icon={item.status === 'uploading' || item.status === 'restoring' ? <LoadingOutlined aria-hidden /> : <PaperClipOutlined aria-hidden />}
              onClick={() => setPreviewId(item.attachment?.id)}><span style={{ overflow: 'hidden', textOverflow: 'ellipsis' }}>{name}</span></Button>
            <Button type="text" size="small" icon={<CloseOutlined aria-hidden />} aria-label={t('chat.attachments.remove', { name })}
              style={{ minWidth: 32, minHeight: 32 }} onClick={() => onRemove?.(item.key)} />
          </div>
          <div id={descriptionId} style={{ paddingInline: 4, fontSize: token.fontSizeSM, color: item.status === 'failed' ? token.colorError : token.colorTextSecondary }}>
            {item.status === 'ready' && item.attachment ? extractionSummary(t, item.attachment)
              : item.status === 'restoring' ? t('common.loading') : t(`chat.attachments.${item.error || item.status}`)}
          </div>
        </div>;
      })}
      <div style={{ width: '100%', color: token.colorTextSecondary }}>{t('chat.attachments.taskRequired')}</div>
      {attachments.some(item => imageReady(item.attachment)) && <div className="workspace-attachment-hint">
        {t('chat.attachments.imageModelHint')}
      </div>}
    </div>
    <AttachmentPreview attachment={preview || null} onClose={() => setPreviewId(undefined)} />
  </>;
}
