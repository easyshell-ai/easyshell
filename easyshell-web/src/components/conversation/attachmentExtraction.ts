import type { TFunction } from 'i18next';
import type { AttachmentExtraction } from '../../types';

// Old responses synthesized both success codes from MIME and had no coverage field.
export function imageReady(file?: AttachmentExtraction) {
  return file?.parseStatus === 'IMAGE_READY' && file.extractionCoverage === 'NONE';
}

export function extractionSummary(t: TFunction, file: AttachmentExtraction): string {
  const { parseStatus, extractionCoverage, textPages, totalPages } = file;
  if (imageReady(file)) return t('chat.attachments.imageReady');
  if (parseStatus === 'SIZE_LIMIT') return t('chat.attachments.sizeLimit');
  if (parseStatus === 'TIMEOUT') return t('chat.attachments.timeout');
  if ((parseStatus !== 'TEXT_EXTRACTED' && parseStatus !== 'NO_TEXT')
    || (extractionCoverage !== 'COMPLETE' && extractionCoverage !== 'PAGE_LIMIT' && extractionCoverage !== 'CHAR_LIMIT')) {
    return t('chat.attachments.unverified');
  }

  const summary = [parseStatus === 'NO_TEXT' ? t('chat.attachments.noText') : t('chat.attachments.textExtracted')];
  switch (extractionCoverage) {
    case 'COMPLETE': summary.push(t('chat.attachments.complete')); break;
    case 'PAGE_LIMIT': summary.push(t('chat.attachments.pageLimit')); break;
    case 'CHAR_LIMIT': summary.push(t('chat.attachments.charLimit')); break;
  }
  if (textPages != null && totalPages != null && Number.isSafeInteger(textPages) && Number.isSafeInteger(totalPages)
    && textPages >= 0 && textPages <= totalPages) {
    summary.push(t('chat.attachments.pages', { textPages, totalPages }));
  }
  return summary.join(' · ');
}
