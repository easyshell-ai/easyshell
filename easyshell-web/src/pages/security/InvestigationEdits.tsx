import { useRef, useState } from 'react';
import { Alert, Button, Collapse, Space, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { getSecurityInvestigationEdits, type SecurityInvestigationEdit } from '../../api/security';

const PAGE_SIZE = 25;

export default function InvestigationEdits({ scanId, version }: { scanId: number; version: number | null }) {
  const { t } = useTranslation();
  const [edits, setEdits] = useState<SecurityInvestigationEdit[]>([]);
  const [more, setMore] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(false);
  const request = useRef(0);

  async function load(beforeId?: number) {
    const generation = ++request.current;
    setLoading(true);
    setError(false);
    try {
      const response = await getSecurityInvestigationEdits(scanId, beforeId);
      if (generation !== request.current) return;
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('edits');
      setEdits(previous => beforeId == null ? response.data : [...previous, ...response.data]);
      setMore(response.data.length === PAGE_SIZE);
    } catch {
      if (generation === request.current) setError(true);
    } finally {
      if (generation === request.current) setLoading(false);
    }
  }

  return <Collapse ghost items={[{
    key: `${scanId}:${version}`,
    label: t('security.invest.detail.editHistory'),
    children: <Space orientation="vertical" style={{ width: '100%' }}>
      {error && <Alert type="error" title={t('common.requestFailed')} action={<Button onClick={() => void load()}>{t('common.refresh')}</Button>} />}
      <Typography.Text type="secondary">{t('security.invest.detail.editHistoryCoverage')}</Typography.Text>
      {!loading && !error && !edits.length && <Typography.Text type="secondary">{t('security.invest.detail.noEdits')}</Typography.Text>}
      <Collapse items={edits.map(edit => ({
        key: edit.id,
        label: `${dayjs(edit.createdAt).format('YYYY-MM-DD HH:mm:ss')} · ${edit.findingId == null
          ? t('security.invest.detail.aiSummary') : edit.kind === 'SCRIPT'
            ? `${t('security.invest.detail.scriptEdit')} #${edit.findingId}` : `#${edit.findingId}`} · ${edit.previousVersion ?? '—'} → ${edit.currentVersion ?? '—'}`,
        children: <Space orientation="vertical" style={{ width: '100%' }}>
          <Typography.Text type="secondary">{t('security.invest.detail.editActor', { id: edit.actorUserId })}</Typography.Text>
          <Typography.Paragraph>{edit.reason}</Typography.Paragraph>
          <Typography.Text strong>{t('security.invest.detail.beforeEdit')}</Typography.Text>
          <pre style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', margin: 0 }}>{JSON.stringify(edit.before, null, 2)}</pre>
          <Typography.Text strong>{t('security.invest.detail.afterEdit')}</Typography.Text>
          <pre style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', margin: 0 }}>{JSON.stringify(edit.after, null, 2)}</pre>
        </Space>,
      }))} />
      {loading && <Spin size="small" />}
      {more && <Button disabled={loading} onClick={() => void load(edits.at(-1)?.id)}>{t('security.invest.detail.moreEdits')}</Button>}
    </Space>,
  }]} onChange={keys => { if (keys.length) void load(); }} />;
}
