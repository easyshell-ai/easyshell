import { useState } from 'react';
import { Alert, Form, Input, Radio, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { AssetAppearanceEditor } from '../../components/common/AssetAppearance';
import FormModal from '../../components/form/FormModal';
import type { HostProvisionRequest } from '../../types';
import { validTargetAddress } from './targetAddress';
import { useHostOwner } from './useHostOwner';

type HostDraft = Omit<HostProvisionRequest, 'sshPort'> & { sshPort: string };

const defaults = {
  sshPort: '22', sshUsername: 'root', authType: 'password', authMode: 'legacy', deployNow: false,
} as const;

interface AddHostModalProps {
  busy: boolean;
  onClose: () => void;
  onSubmit: (request: HostProvisionRequest) => void;
  recovery?: React.ReactNode;
}

export default function AddHostModal({ busy, onClose, onSubmit, recovery }: AddHostModalProps) {
  const { t } = useTranslation();
  const current = useHostOwner();
  const [form] = Form.useForm<HostDraft>();
  const [dirty, setDirty] = useState(false);
  const authType = Form.useWatch('authType', form);
  const authMode = Form.useWatch('authMode', form);
  const deployNow = Form.useWatch('deployNow', form);

  const checkDraft = () => {
    // Include credentials temporarily hidden by an authentication method change.
    const values = form.getFieldsValue(true);
    setDirty(!!(values.ip || values.hostName || values.sshPassword || values.sshPrivateKey
      || values.appearance?.icon || values.appearance?.color || values.deployNow
      || values.sshPort !== defaults.sshPort || values.sshUsername !== defaults.sshUsername
      || values.authType !== defaults.authType || values.authMode !== defaults.authMode));
  };

  const submit = ({ ip, sshPort, sshPassword, sshPrivateKey, ...values }: HostDraft) => {
    if (busy || recovery || !current()) return;
    onSubmit({
      ...values, ip: ip.trim(), sshPort: Number(sshPort),
      ...(values.authType === 'key' ? { sshPrivateKey } : { sshPassword }),
    });
  };

  return <FormModal open title={t('host.addServer')} busy={busy} dirty={dirty}
    onCancel={onClose} onOk={() => form.submit()}
    okButtonProps={{ disabled: !!recovery }}
    okText={t(deployNow ? 'host.addAndDeploy' : 'host.addOnly')} cancelText={t('common.cancel')}>
    {recovery}
    <Form form={form} layout="vertical" disabled={busy} initialValues={defaults}
      onValuesChange={checkDraft} onFinish={submit} scrollToFirstError={{ focus: true }}>
      <section className="es-form-section">
        <div className="es-form-grid host-target-grid">
          <Form.Item name="ip" label={t('host.targetAddress')} validateFirst rules={[
            { required: true, whitespace: true, message: t('host.invalidTargetAddress') },
            { validator: (_, value) => validTargetAddress(value) ? Promise.resolve()
              : Promise.reject(new Error(t('host.invalidTargetAddress'))) },
          ]}>
            <Input placeholder={t('host.ipPlaceholder')} autoCapitalize="none" spellCheck={false} />
          </Form.Item>
          <Form.Item name="sshPort" label={t('host.sshPort')} validateFirst rules={[
            { required: true, message: t('host.pleaseInputPort') },
            { pattern: /^\d+$/, message: t('host.invalidSshPort') },
            { transform: Number, type: 'integer', min: 1, max: 65535, message: t('host.invalidSshPort') },
          ]}>
            <Input inputMode="numeric" />
          </Form.Item>
        </div>
        <div className="es-form-grid">
          <Form.Item name="hostName" label={t('host.hostName')} rules={[{ max: 128 }]}>
            <Input placeholder={t('host.hostNamePlaceholder')} />
          </Form.Item>
          <Form.Item name="sshUsername" label={t('host.username')} rules={[
            { required: true, whitespace: true, message: t('host.pleaseInputUsername') }, { max: 64 },
          ]}>
            <Input placeholder="root" autoCapitalize="none" spellCheck={false} />
          </Form.Item>
        </div>
      </section>
      <section className="es-form-section">
        <Form.Item name="authType" label={t('host.authType')}>
          <Radio.Group aria-label={t('host.authType')}>
            <Radio value="password">{t('host.authTypePassword')}</Radio>
            <Radio value="key">{t('host.sshPrivateKey')}</Radio>
          </Radio.Group>
        </Form.Item>
        {authType === 'key' ? (
          <Form.Item key="key" name="sshPrivateKey" label={t('host.sshPrivateKey')} rules={[
            { required: true, whitespace: true, message: t('host.pleaseInputPrivateKey') }, { max: 32768 },
          ]}>
            <Input.TextArea className="es-form-code" rows={6} placeholder={t('host.privateKeyPlaceholder')}
              autoComplete="off" autoCapitalize="none" autoCorrect="off" spellCheck={false} />
          </Form.Item>
        ) : (
          <Form.Item key="password" name="sshPassword" label={t('host.password')} rules={[
            { required: true, whitespace: true, message: t('host.pleaseInputPassword') }, { max: 256 },
          ]}>
            <Input.Password autoComplete="new-password" placeholder={t('host.passwordPlaceholder')} />
          </Form.Item>
        )}
      </section>
      <section className="es-form-section">
        <Form.Item name="authMode" label={t('hostLifecycle.manualInstall.mode')}
          extra={t(authMode === 'bound' ? 'hostLifecycle.manualInstall.modeBoundHint' : 'hostLifecycle.manualInstall.modeLegacyHint')}>
          <Radio.Group aria-label={t('hostLifecycle.manualInstall.mode')}>
            <Radio value="legacy">{t('hostLifecycle.manualInstall.modeLegacy')}</Radio>
            <Radio value="bound">{t('hostLifecycle.manualInstall.modeBound')}</Radio>
          </Radio.Group>
        </Form.Item>
        <Form.Item name="appearance" noStyle><AssetAppearanceEditor kind="host" disabled={busy} /></Form.Item>
        <Form.Item className="es-form-toggle" name="deployNow" valuePropName="checked"
          label={t('host.deployNow')} extra={t('host.deployNowTip')}>
          <Switch />
        </Form.Item>
        {deployNow && <Alert type="info" showIcon title={t('host.tofuHint')} description={t('host.tofuHintDetail')} />}
      </section>
    </Form>
  </FormModal>;
}
