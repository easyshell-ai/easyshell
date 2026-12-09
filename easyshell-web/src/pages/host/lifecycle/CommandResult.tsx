import { Alert, Button, Descriptions, Input, Space, Typography, message } from 'antd';
import { CopyOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type { HostBootstrapSession } from '../../../types';
import LifecycleStatusTag from './LifecycleStatusTag';
import { copyText } from './clipboard';
import { visibleError } from '../../../i18n/visibleError';

interface CommandResultProps {
  session: HostBootstrapSession;
  commandTitleKey?: string;
  commandHintKey?: string;
  oldCredentialsKey?: string;
  showWarnings?: boolean;
  onRefresh?: () => void;
  refreshing?: boolean;
}

function warningLabel(t: (key: string) => string, warning: string): string {
  if (warning.startsWith('HTTP_TRANSPORT_INSECURE')) return t('hostLifecycle.warnings.httpTransport');
  if (warning.startsWith('BOUND_HTTP_INSECURE')) return t('hostLifecycle.warnings.boundHttp');
  if (warning.startsWith('BOUND_IDENTITY_REPLACED_ON_REGISTRATION')) return t('hostLifecycle.mode.boundSwitchWarning');
  return visibleError(t, warning, t('common.unknown'));
}

export default function CommandResult({
  session,
  commandTitleKey = 'hostLifecycle.common.command',
  commandHintKey = 'hostLifecycle.common.tokenWarning',
  oldCredentialsKey,
  showWarnings = true,
  onRefresh,
  refreshing,
}: CommandResultProps) {
  const { t } = useTranslation();
  const expired = session.status === 'EXPIRED';
  const rawWarnings = session.warnings ?? [];
  // The bound warning already covers the HTTP transport concern.
  const warnings = rawWarnings.filter(warning =>
    !(warning.startsWith('HTTP_TRANSPORT_INSECURE')
      && rawWarnings.some(item => item.startsWith('BOUND_HTTP_INSECURE'))));

  const copy = async () => {
    if (!session.command) return;
    try {
      await copyText(session.command);
      message.success(t('hostLifecycle.common.copied'));
    } catch {
      message.error(t('hostLifecycle.common.copyFailed'));
    }
  };

  return <Space direction="vertical" size={16} style={{ width: '100%' }}>
    <Descriptions size="small" column={{ xs: 1, sm: 2 }} items={[
      { key: 'status', label: t('hostLifecycle.common.status'), children: <LifecycleStatusTag status={session.status} /> },
      { key: 'mode', label: t('hostLifecycle.common.mode'), children: t(`hostLifecycle.modes.${session.mode}`) },
      { key: 'operation', label: t('hostLifecycle.common.operation'), children: t(`hostLifecycle.operations.${session.operation}`) },
      { key: 'expires', label: t('hostLifecycle.common.expiresAt'), children: dayjs(session.expiresAt).format('YYYY-MM-DD HH:mm:ss') },
      { key: 'server', label: t('hostLifecycle.common.serverUrl'), children: <Typography.Text code>{session.serverUrl || '-'}</Typography.Text> },
      { key: 'hostname', label: t('hostLifecycle.common.hostname'), children: session.hostname || '-' },
    ]} />

    {showWarnings && warnings.length > 0 && <Alert
      type="warning"
      showIcon
      title={t('hostLifecycle.common.warnings')}
      description={<ul style={{ margin: 0, paddingInlineStart: 20 }}>
        {warnings.map(warning => <li key={warning}>{warningLabel(t, warning)}</li>)}
      </ul>}
    />}

    {oldCredentialsKey && <Alert type="warning" showIcon title={t(oldCredentialsKey)} />}

    {expired && <Alert type="warning" showIcon title={t('hostLifecycle.common.expired')} />}

    {session.command ? <>
      <div>
        <Typography.Text strong>{t(commandTitleKey)}</Typography.Text>
        <Typography.Paragraph type="secondary" style={{ marginBottom: 8, marginTop: 4 }}>
          {t(commandHintKey)}
        </Typography.Paragraph>
        <Input.TextArea
          readOnly
          value={session.command}
          autoSize={{ minRows: 3, maxRows: 8 }}
          aria-label={t(commandTitleKey)}
          style={{ fontFamily: 'monospace' }}
        />
        <Space style={{ marginTop: 8 }} wrap>
          <Button icon={<CopyOutlined />} onClick={() => void copy()}>{t('hostLifecycle.common.copy')}</Button>
          {onRefresh && <Button icon={<ReloadOutlined />} loading={refreshing} onClick={onRefresh}>{t('hostLifecycle.common.refresh')}</Button>}
        </Space>
      </div>
    </> : session.status === 'WAITING' && <Alert type="warning" showIcon title={t('hostLifecycle.common.commandUnavailable')} />}

    {session.error && !expired && <Alert type="error" showIcon title={visibleError(t, session.error, t('common.operationFailed'))} />}
  </Space>;
}
