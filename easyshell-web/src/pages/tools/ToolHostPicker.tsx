import { useEffect, useMemo, useState } from 'react';
import { Alert, Button, Card, Col, Empty, Input, Progress, Row, Tag, Typography, theme } from 'antd';
import { CodeOutlined, DesktopOutlined, FolderOpenOutlined, ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import PageShell from '../../layouts/PageShell';
import { getHostList } from '../../api/host';
import { getResourceColor } from '../../utils/status';
import type { Agent } from '../../types';
import './tools.css';

export type CommonToolMode = 'terminal' | 'files';
const EMPTY_HOSTS: Agent[] = [];

/**
 * Shared host picker for the Common tools section. Online hosts open the
 * selected tool; offline hosts remain visible but cannot be opened.
 */
export default function ToolHostPicker({ mode }: { mode: CommonToolMode }) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [result, setResult] = useState<{ version: number; hosts: Agent[]; error: boolean }>();
  const [search, setSearch] = useState('');
  const [requestVersion, setRequestVersion] = useState(0);

  const hosts = result?.hosts ?? EMPTY_HOSTS;
  const loading = result?.version !== requestVersion;
  const error = !loading && result.error;
  const refresh = () => setRequestVersion(value => value + 1);

  useEffect(() => {
    const request = new AbortController();
    getHostList(request.signal).then(res => res.code === 200 ? res.data : null).catch(() => null).then(rows => {
      if (!request.signal.aborted) setResult({ version: requestVersion, hosts: rows ?? [], error: !rows });
    });
    return () => request.abort();
  }, [requestVersion]);

  const filtered = useMemo(() => {
    const query = search.trim().toLowerCase();
    return hosts.filter(host => !query || `${host.hostname || ''} ${host.ip || ''} ${host.id || ''}`.toLowerCase().includes(query));
  }, [hosts, search]);
  const onlineCount = hosts.filter(host => host.status === 1).length;
  const isTerminal = mode === 'terminal';
  const titleKey = isTerminal ? 'nav.terminal' : 'nav.files';
  const descriptionKey = isTerminal ? 'commonTools.terminalDescription' : 'commonTools.filesDescription';
  const targetPath = (host: Agent) => `/${isTerminal ? 'terminal' : 'files'}/${encodeURIComponent(host.id)}`;

  return (
    <PageShell
      title={t(titleKey)}
      icon={isTerminal ? <CodeOutlined /> : <FolderOpenOutlined />}
      description={t(descriptionKey)}
      extra={<Button icon={<ReloadOutlined />} onClick={refresh} loading={loading}>{t('common.refresh')}</Button>}
      filter={<div className="tool-filter-bar">
        <Input
          allowClear
          prefix={<SearchOutlined />}
          value={search}
          onChange={event => setSearch(event.target.value)}
          placeholder={t('commonTools.searchHost')}
          aria-label={t('commonTools.searchHost')}
          style={{ width: 300, maxWidth: '100%' }}
        />
        <Tag color="success">{t('host.online')}: {onlineCount}</Tag>
        <Typography.Text type="secondary" className="tool-filter-hint">{t('commonTools.onlineOnly')}</Typography.Text>
      </div>}
    >
      {error ? (
        <Alert
          type="error"
          showIcon
          title={t('host.agentsLoadFailed')}
          action={<Button onClick={refresh}>{t('common.refresh')}</Button>}
        />
      ) : loading && hosts.length === 0 ? (
        <Card className="tool-host-empty"><Typography.Text type="secondary">{t('common.loading')}</Typography.Text></Card>
      ) : filtered.length === 0 ? (
        <Card className="tool-host-empty"><Empty description={search ? t('host.noMatchingRecords') : t('commonTools.noHosts')} /></Card>
      ) : (
        <Row gutter={[16, 16]}>
          {filtered.map(host => {
            const online = host.status === 1;
            const disabled = !online;
            return (
              <Col xs={24} md={12} xl={8} key={host.id}>
                <Card
                  className={`tool-host-card${disabled ? ' is-disabled' : ''}`}
                  hoverable={online}
                  onClick={() => { if (online) navigate(targetPath(host)); }}
                  role="button"
                  tabIndex={online ? 0 : -1}
                  aria-disabled={!online}
                  onKeyDown={event => {
                    if (online && (event.key === 'Enter' || event.key === ' ')) {
                      event.preventDefault();
                      navigate(targetPath(host));
                    }
                  }}
                >
                  <div className="tool-host-head">
                    <span className="tool-host-icon" style={{ color: token.colorPrimary }}><DesktopOutlined /></span>
                    <div className="tool-host-identity">
                      <strong>{host.hostname || host.ip || host.id}</strong>
                      <span>{host.ip || '—'}{host.os ? ` · ${host.os}` : ''}{host.arch ? ` · ${host.arch}` : ''}</span>
                    </div>
                    <Tag color={online ? 'success' : 'default'}>{online ? t('host.online') : t('host.offline')}</Tag>
                  </div>
                  <div className="tool-host-metrics">
                    {([
                      ['CPU', host.cpuUsage],
                      [t('host.memory'), host.memUsage],
                      [t('host.disk'), host.diskUsage],
                    ] as const).map(([label, value]) => (
                      <div className="tool-host-metric" key={String(label)}>
                        <span title={label}>{label}</span>
                        {typeof value === 'number'
                          ? <Progress percent={Number(value.toFixed(1))} size="small" strokeColor={getResourceColor(value)} style={{ margin: 0 }} />
                          : <Typography.Text type="secondary">—</Typography.Text>}
                      </div>
                    ))}
                  </div>
                  <div className="tool-host-footer">
                    <span>{t('host.lastHeartbeat')}: {host.lastHeartbeat ? dayjs(host.lastHeartbeat).format('MM-DD HH:mm:ss') : '—'}</span>
                    <Button type={online ? 'primary' : 'default'} size="small" disabled={!online}>
                      {isTerminal ? t('host.terminal') : t('terminal.files.title')}
                    </Button>
                  </div>
                </Card>
              </Col>
            );
          })}
        </Row>
      )}
    </PageShell>
  );
}
