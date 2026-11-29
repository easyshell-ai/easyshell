import { useEffect, useState } from 'react';
import { Alert, Button, Space, theme } from 'antd';
import {
  ArrowLeftOutlined,
  CodeOutlined,
  FolderOpenOutlined,
  ReloadOutlined,
  UploadOutlined,
} from '@ant-design/icons';
import { useNavigate, useParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';
import FileManager from '../terminal/components/FileManager';
import BatchUploadModal from '../terminal/components/BatchUploadModal';
import { getHostDetail } from '../../api/host';
import type { Agent } from '../../types';
import '../terminal/terminal.css';

export default function FileManagerPage() {
  const { agentId } = useParams<{ agentId: string }>();
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [host, setHost] = useState<Agent | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [managerKey, setManagerKey] = useState(0);
  const [hostVersion, setHostVersion] = useState(0);
  const [currentPath, setCurrentPath] = useState('/');
  const [batchUploadOpen, setBatchUploadOpen] = useState(false);
  const [refreshToken, setRefreshToken] = useState(0);

  useEffect(() => {
    let cancelled = false;
    if (!agentId) {
      setError(true);
      setLoading(false);
      return undefined;
    }
    setLoading(true);
    setError(false);
    void getHostDetail(agentId)
      .then(response => {
        if (cancelled) return;
        if (response.code === 200 && response.data) {
          setHost(response.data);
        } else {
          setError(true);
        }
      })
      .catch(() => { if (!cancelled) setError(true); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [agentId, hostVersion]);

  const online = host?.status === 1;
  const hostTitle = host?.hostname || host?.id || agentId;
  const hostLabel = [hostTitle, host?.ip, host?.os].filter(Boolean).join(' · ') || undefined;
  return (
    <PageShell
      title={t('terminal.files.title')}
      icon={<FolderOpenOutlined />}
      description={hostLabel}
      extra={<Space wrap>
        <Button icon={<ArrowLeftOutlined />} onClick={() => navigate('/files')}>{t('commonTools.backToHosts')}</Button>
        <Button icon={<UploadOutlined />} disabled={!online} onClick={() => setBatchUploadOpen(true)}>{t('terminal.files.batchUploadAction')}</Button>
        <Button icon={<CodeOutlined />} disabled={!online} onClick={() => navigate(`/terminal/${encodeURIComponent(agentId || '')}`)}>{t('host.terminal')}</Button>
        <Button icon={<ReloadOutlined />} loading={loading} onClick={() => { setHostVersion(value => value + 1); setManagerKey(key => key + 1); }}>{t('common.refresh')}</Button>
      </Space>}
      loading={loading}
    >
      {!online && !loading && (
        <Alert
          type="warning"
          showIcon
          title={t('commonTools.filesOffline')}
          style={{ marginBottom: 12 }}
        />
      )}
      {error ? (
        <Alert
          type="error"
          showIcon
          title={t('hostDetail.notFound')}
          action={<Button onClick={() => navigate('/files')}>{t('commonTools.backToHosts')}</Button>}
        />
      ) : agentId && host && online ? (
        <div className="file-page-manager" style={{ color: token.colorText }}>
          <FileManager
            key={managerKey}
            agentId={agentId}
            visible
            variant="page"
            hostLabel={[hostTitle, host?.ip].filter(Boolean).join(' · ') || agentId}
            onPathChange={(_agentId, path) => setCurrentPath(path)}
            refreshToken={refreshToken}
          />
        </div>
      ) : null}

      <BatchUploadModal
        open={batchUploadOpen}
        onClose={() => setBatchUploadOpen(false)}
        hosts={agentId && host ? [{
          id: agentId,
          label: hostTitle || agentId,
          online: online === true,
        }] : []}
        defaultDir={currentPath}
        onCompleted={() => setRefreshToken(value => value + 1)}
      />
    </PageShell>
  );
}
