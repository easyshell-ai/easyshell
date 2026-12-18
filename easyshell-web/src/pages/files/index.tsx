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
  return <HostFiles key={agentId} agentId={agentId} />;
}

function HostFiles({ agentId }: { agentId?: string }) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [result, setResult] = useState<{ version: number; host?: Agent }>();
  const [hostVersion, setHostVersion] = useState(0);
  const loading = !!agentId && result?.version !== hostVersion;
  const host = loading ? undefined : result?.host;
  const error = !loading && !host;
  const [currentPath, setCurrentPath] = useState('/');
  const [batchUploadOpen, setBatchUploadOpen] = useState(false);
  const [refreshToken, setRefreshToken] = useState(0);

  useEffect(() => {
    if (!agentId) return;
    const request = new AbortController();
    void getHostDetail(agentId, request.signal).then(response => {
      if (request.signal.aborted) return;
      const host = response.code === 200 && response.data?.id === agentId ? response.data : undefined;
      setResult({ version: hostVersion, host });
    }).catch(() => { if (!request.signal.aborted) setResult({ version: hostVersion }); });
    return () => request.abort();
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
        <Button icon={<ReloadOutlined />} loading={loading} onClick={() => { setBatchUploadOpen(false); setHostVersion(value => value + 1); }}>{t('common.refresh')}</Button>
      </Space>}
      loading={loading}
    >
      {host && !online && (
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
            key={hostVersion}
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
