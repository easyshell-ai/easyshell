import { useEffect, useState } from 'react';
import { Alert, Badge, Button, Modal, Space, Tooltip, Typography, theme } from 'antd';
import { WarningOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getServerInfo, type ServerInfo } from '../api/system';
import { requestSettings } from '../utils/settingsNavigation';

/**
 * Persistent transport warning for the advertised agent address and the browser session.
 * Deliberately not dismissible: HTTP exposes login, agent bootstrap material and terminal
 * traffic to network attackers until the deployment is moved behind TLS.
 */
export default function TransportSecurityNotice() {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [info, setInfo] = useState<ServerInfo | null>(null);
  const [open, setOpen] = useState(false);

  useEffect(() => {
    let cancelled = false;
    // Resolve through a microtask so a mocked or unavailable request module cannot throw
    // synchronously during render and tear down the entire shell.
    Promise.resolve()
      .then(() => getServerInfo())
      .then((response) => {
        if (!cancelled && response.code === 200) setInfo(response.data ?? null);
      })
      .catch(() => { /* the warning is advisory; an unavailable endpoint must not break the shell */ });
    return () => { cancelled = true; };
  }, []);

  if (!info) return null;
  const pageSecure = typeof window === 'undefined' || window.location.protocol === 'https:';
  const missing = !info.effectiveUrl;
  const localOnly = !missing && info.localOnly;
  const insecure = !missing && !localOnly && (!pageSecure || !info.effectiveUrlSecure);
  if (!missing && !localOnly && !insecure) return null;

  const summary = missing ? t('header.tlsWarningMissing')
    : localOnly ? t('header.tlsWarningLocalOnly')
      : t('header.tlsWarningInsecure');
  return <>
    <Tooltip title={summary}>
      <Badge dot status="warning" offset={[-2, 2]}>
        <Button
          type="text"
          className="es-header-control"
          icon={<WarningOutlined style={{ color: token.colorWarning }} />}
          aria-label={t('header.tlsWarningAria')}
          data-testid="transport-security-warning"
          onClick={() => setOpen(true)}
        />
      </Badge>
    </Tooltip>
    <Modal
      open={open}
      title={t('header.tlsWarningTitle')}
      onCancel={() => setOpen(false)}
      footer={<Space>
        <Button onClick={() => setOpen(false)}>{t('common.close')}</Button>
        <Button type="primary" onClick={() => { setOpen(false); requestSettings('system'); }}>
          {t('header.tlsWarningConfigure')}
        </Button>
      </Space>}
    >
      <Alert
        type="warning"
        showIcon
        title={summary}
        description={missing ? t('header.tlsWarningDescriptionMissing')
          : localOnly ? t('header.tlsWarningDescriptionLocalOnly')
            : t('header.tlsWarningDescriptionInsecure')}
      />
      {!missing && <Typography.Paragraph style={{ marginTop: 16, marginBottom: 0 }}>
        <Typography.Text type="secondary">{t('header.tlsWarningEffectiveUrl')}: </Typography.Text>
        <Typography.Text code>{info.effectiveUrl}</Typography.Text>
      </Typography.Paragraph>}
      <Typography.Paragraph type="secondary" style={{ marginTop: 12 }}>
        {t('header.tlsWarningBound')}
      </Typography.Paragraph>
    </Modal>
  </>;
}
