import { useCallback, useState } from 'react';
import { Alert, Button, Modal, Spin, Typography } from 'antd';
import { CodeOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getOpsScriptVersion } from '../../api/aiOps';
import { useOpsResource } from '../../hooks/useOpsResource';
import { maskChatSecrets } from '../../utils/chatDisplay';
import './ai-ops.css';

function Snapshot({ id }: { id: number }) {
  const { t } = useTranslation();
  const load = useCallback(() => getOpsScriptVersion(id), [id]);
  const { data, loading, error, reload } = useOpsResource(load);
  if (loading) return <Spin />;
  if (error) return <Alert type="error" showIcon title={t('aiOps.repairUnavailable')}
    action={<Button onClick={reload}>{t('common.retry')}</Button>} />;
  if (!data) return null;
  return <>
    <Typography.Text code>{data.interpreter}</Typography.Text>
    <pre style={{ marginBlock: 12, whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', maxHeight: '60vh', overflow: 'auto' }}>
      {maskChatSecrets(data.scriptPreview)}
    </pre>
  </>;
}

export default function OpsScriptVersion({ version, detailAction = false }: { version: number | string; detailAction?: boolean }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const id = Number(version);
  if (!Number.isSafeInteger(id) || id <= 0) return <Typography.Text>{version}</Typography.Text>;
  const title = `${t('aiOps.scriptVersion')} #${id}`;
  return <>
    <Button type={detailAction ? 'default' : 'link'} icon={detailAction ? <CodeOutlined /> : undefined}
      onClick={() => setOpen(true)}>{title}</Button>
    <Modal open={open} className="ops-editor" title={title} onCancel={() => setOpen(false)} footer={null}
      width="min(560px, calc(100vw - 24px))" destroyOnHidden>
      {open && <Snapshot id={id} />}
    </Modal>
  </>;
}
