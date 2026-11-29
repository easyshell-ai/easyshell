import { Alert, Button, Descriptions, Input, Space, Typography, message } from 'antd';
import { CopyOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type { HostBootstrapSession } from '../../../types';
import LifecycleStatusTag from './LifecycleStatusTag';
import { copyText } from './clipboard';

interface CommandResultProps {
  session: HostBootstrapSession;
  commandTitleKey?: string;
  commandHintKey?: string;
  oldCredentialsKey?: string;
  onRefresh?: () => void;
  refreshing?: boolean;
}

export default function CommandResult({
  session,
  commandTitleKey = 'hostLifecycle.common.command',
  commandHintKey = 'hostLifecycle.common.tokenWarning',
  oldCredentialsKey,
  onRefresh,
  refreshing,
}: CommandResultProps) {
  const { t } = useTranslation();
  const expired = session.status === 'EXPIRED';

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

    {(session.warnings?.length ?? 0) > 0 && <Alert
      type="warning"
      showIcon
      title={t('hostLifecycle.common.warnings')}
      description={<ul style={{ margin: 0, paddingInlineStart: 20 }}>
        {session.warnings!.map(warning => <li key={warning}>{warning}</li>)}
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
    </> : <Alert type="warning" showIcon title={t('hostLifecycle.common.commandUnavailable')} />}

    {session.error && <Alert type="error" showIcon title={session.error} />}
  </Space>;
}
