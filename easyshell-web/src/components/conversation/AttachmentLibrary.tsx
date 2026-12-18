import { useEffect, useId, useMemo, useState, useSyncExternalStore } from 'react';
import { Alert, Button, Checkbox, Flex, Input, Pagination, Popconfirm, Spin, theme, Typography } from 'antd';
import { DeleteOutlined, FileImageOutlined, FilePdfOutlined, FileTextOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { deleteUnusedUpload, listMyUploads, uploadPreview, type LibraryUpload, type UploadPage } from '../../api/chatAttachments';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import labels from '../../i18n/attachmentLibrary.json';
import { normalizeLanguage } from '../../i18n/localeResources';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { formatTime } from '../../utils/format';
import type { AiChatAttachment } from '../../types';
import AttachmentPreview from './AttachmentPreview';
import { extractionSummary } from './attachmentExtraction';

const pageSize = 10;
type Picker = { remaining: number; attached: string[]; onAdd: (files: LibraryUpload[]) => void };

function size(bytes: number, language: string) {
  const unit = bytes >= 1024 ** 3 ? 3 : bytes >= 1024 ** 2 ? 2 : bytes >= 1024 ? 1 : 0;
  return `${(bytes / 1024 ** unit).toLocaleString(language, { maximumFractionDigits: 1 })} ${['B', 'KiB', 'MiB', 'GiB'][unit]}`;
}

function UploadList({ picker, epoch }: { picker?: Picker; epoch: number }) {
  const { t, i18n } = useTranslation();
  const language = normalizeLanguage(i18n?.resolvedLanguage || i18n?.language);
  const text = labels[language];
  const { token } = theme.useToken();
  const listId = useId();
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(0);
  const [revision, setRevision] = useState(0);
  const [deleting, setDeleting] = useState<string>();
  const [deleteFailed, setDeleteFailed] = useState(false);
  const [preview, setPreview] = useState<AiChatAttachment | null>(null);
  const [selected, setSelected] = useState<LibraryUpload[]>([]);
  const query = search.trim();
  const request = useMemo(() => ({ query, page, revision }), [query, page, revision]);
  const [response, setResponse] = useState<{ request: typeof request; data?: UploadPage }>();
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    const timer = window.setTimeout(() => {
      void listMyUploads(request.query, request.page, pageSize, signal).then(result => {
        if (signal.aborted || getSessionEpoch() !== epoch) return;
        if (result.code !== 200 || !Array.isArray(result.data?.items)) throw new Error('Uploads unavailable');
        if (request.page && !result.data.items.length) setPage(0);
        else setResponse({ request, data: result.data });
      }).catch(() => {
        if (!signal.aborted && epoch === getSessionEpoch()) setResponse({ request });
      });
    }, request.query ? 220 : 0);
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [request, epoch]);

  const data = response?.request === request ? response.data : undefined;
  const refresh = () => setRevision(value => value + 1);
  async function remove(id: string) {
    if (picker || deleting || epoch !== getSessionEpoch()) return;
    setDeleting(id);
    setDeleteFailed(false);
    try {
      const result = await deleteUnusedUpload(id);
      if (result.code !== 200) setDeleteFailed(true);
    } catch {
      setDeleteFailed(true);
    } finally {
      setDeleting(undefined);
      refresh();
    }
  }

  return <div style={{ display: 'grid', gridTemplateColumns: 'minmax(0, 1fr)', gap: token.marginSM }}>
    {!picker && <Typography.Title level={4} style={{ margin: 0 }}>{text.title}</Typography.Title>}
    <Typography.Text type="secondary">{picker ? text.pick : text.hint}</Typography.Text>
    <Input prefix={<SearchOutlined aria-hidden />} placeholder={text.search} aria-label={text.search}
      value={search} maxLength={255} allowClear onChange={event => { setSearch(event.target.value); setPage(0); }} />
    {deleteFailed && <Alert type="error" title={t('common.deleteFailed')} />}
    {response?.request !== request ? <Spin /> : !data ? <Alert type="error" title={t('common.requestFailed')}
      action={<Button onClick={refresh}>{t('common.retry')}</Button>} /> : <>
      <Flex align="center" justify="space-between" gap="small" wrap>
        <span role="status">{t('common.totalItems', { count: data.total })}</span>
        <strong style={{ fontVariantNumeric: 'tabular-nums' }}>{size(data.totalBytes, language)}</strong>
      </Flex>
      {!data.items.length && <Typography.Text type="secondary">{query ? text.noMatch : text.empty}</Typography.Text>}
      <ul aria-label={text.title} style={{ margin: 0, padding: 0, listStyle: 'none', maxHeight: picker ? '40dvh' : undefined, overflowY: 'auto' }}>
        {data.items.map(file => {
          const name = maskChatSecrets(file.name);
          const descriptionId = `${listId}-${file.id}`;
          const Icon = file.mediaType.startsWith('image/') ? FileImageOutlined
            : file.mediaType === 'application/pdf' ? FilePdfOutlined : FileTextOutlined;
          const included = picker?.attached.includes(file.id);
          const checked = selected.some(item => item.id === file.id);
          return <li key={file.id} style={{ display: 'flex', alignItems: 'center', gap: token.marginXS,
            borderTop: `1px solid ${token.colorSplit}`, paddingBlock: token.paddingXS, minWidth: 0 }}>
            <Icon aria-hidden style={{ color: token.colorPrimaryText, fontSize: token.fontSizeLG }} />
            <div style={{ flex: 1, minWidth: 0, overflowWrap: 'anywhere' }}>
              {picker ? <Checkbox aria-describedby={descriptionId} style={{ minHeight: 44, alignItems: 'center', width: '100%' }}
                checked={included || checked} disabled={included || (!checked && selected.length >= picker.remaining)}
                onChange={event => setSelected(event.target.checked ? [...selected, file] : selected.filter(item => item.id !== file.id))}>
                {name}
              </Checkbox> : <Button type="link" aria-describedby={descriptionId} onClick={() => setPreview(uploadPreview(file))}
                style={{ height: 'auto', minHeight: 36, padding: 0, whiteSpace: 'normal', textAlign: 'start', maxWidth: '100%' }}>
                <span style={{ minWidth: 0, overflowWrap: 'anywhere' }}>{name}</span>
              </Button>}
              <div style={{ color: token.colorTextSecondary, fontSize: token.fontSizeSM }}>
                <div id={descriptionId}>{extractionSummary(t, file)}</div>
                {size(file.sizeBytes, language)} · {formatTime(file.createdAt)}
                {!picker && file.inUse && <> · {text.used}</>}
              </div>
            </div>
            {!picker && !file.inUse && <Popconfirm title={text.remove} description={name}
              okText={t('common.delete')} cancelText={t('common.cancel')} onConfirm={() => remove(file.id)}
              styles={{ root: { maxWidth: 'min(300px, 84vw)', overflowWrap: 'anywhere' } }}>
              <Button type="text" danger icon={<DeleteOutlined aria-hidden />} style={{ minWidth: 44, minHeight: 44 }}
                aria-label={`${t('common.delete')} ${name}`} loading={deleting === file.id} disabled={!!deleting} />
            </Popconfirm>}
          </li>;
        })}
      </ul>
      {data.matches > pageSize && <Pagination simple current={page + 1} total={data.matches} pageSize={pageSize}
        showSizeChanger={false} onChange={value => setPage(value - 1)} />}
    </>}
    {picker && <Button type="primary" block style={{ minHeight: 44 }} disabled={!selected.length || selected.length > picker.remaining}
      onClick={() => { if (epoch === getSessionEpoch()) picker.onAdd(selected); }}>
      {t('common.add')} ({selected.length}/{picker.remaining})
    </Button>}
    {preview && <AttachmentPreview attachment={preview} onClose={() => setPreview(null)} />}
  </div>;
}

export default function AttachmentLibrary({ picker }: { picker?: Picker }) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  return <UploadList key={epoch} epoch={epoch} picker={picker} />;
}
