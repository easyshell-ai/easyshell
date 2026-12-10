import { useRef, useState, useEffect } from 'react';
import { Alert, Button, Form, Input, theme } from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { completeSetup, type SetupRequest } from '../../api/setup';
import { getSessionEpoch, sanitizeErrorMessage } from '../../api/request';
import { AuthBrand, AuthPreferences } from '../../components/common/AuthPreferences';
import '../login/auth.css';

const hostVolumeCommand = `secret_dir=$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/secrets"}}{{.Source}}{{end}}{{end}}' easyshell-server)
[ -n "$secret_dir" ] && cat -- "$secret_dir/setup_token"`;

function SetupTokenHelp() {
  const { t } = useTranslation();

  return <div className="auth-setup-token-help">
    <p>{t('setup.tokenHint')}</p>
    <pre><code>docker exec -u 0 easyshell-server cat /secrets/setup_token</code></pre>
    <details>
      <summary>{t('setup.tokenOtherMethods')}</summary>
      <p>{t('setup.tokenContainer')}</p>
      <pre><code>cat /secrets/setup_token</code></pre>
      <p>{t('setup.tokenHostVolume')}</p>
      <pre><code>{hostVolumeCommand}</code></pre>
    </details>
    <p>{t('setup.tokenConfigured', { variable: 'EASYSHELL_SETUP_TOKEN' })}</p>
    <p>{t('setup.tokenPrivacy')}</p>
  </div>;
}

export default function Setup() {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const pageInsecure = typeof window !== 'undefined' && window.location.protocol === 'http:';
  const currentOrigin = typeof window !== 'undefined' ? window.location.origin : '';
  const pending = useRef(false);
  const active = useRef(true);
  useEffect(() => { active.current = true; return () => { active.current = false; }; }, []);
  const submit = async (values: SetupRequest) => {
    if (pending.current) return;
    pending.current = true;
    const epoch = getSessionEpoch();
    setLoading(true);
    setError('');
    try {
      const response = await completeSetup(values);
      if (!active.current || epoch !== getSessionEpoch()) return;
      if (response.code !== 200) {
        setError(sanitizeErrorMessage(response.message) || t('setup.failed'));
        return;
      }
      navigate('/login', { replace: true });
    } catch {
      if (active.current && epoch === getSessionEpoch()) setError(t('setup.failed'));
    } finally {
      pending.current = false;
      if (active.current) setLoading(false);
    }
  };
  return <div className="auth-screen" style={{ background: token.colorBgLayout }}>
    <div className="auth-preferences-wrap"><AuthPreferences /></div>
    <div className="auth-card auth-setup-card" style={{ padding: '32px 28px' }}>
      <AuthBrand />
      <h2>{t('setup.title')}</h2>
      <p className="auth-setup-desc">{t('setup.description')}</p>
      {pageInsecure && <Alert type="warning" showIcon title={t('setup.insecureTransportTitle')}
        description={t('setup.insecureTransportDescription')} style={{ marginBottom: 16 }} />}
      {error && <Alert type="error" showIcon title={error} style={{ marginBottom: 16 }} />}
      <Form layout="vertical" onFinish={submit} autoComplete="off" disabled={loading}
        initialValues={{ externalUrl: currentOrigin }}>
        <Form.Item name="setupToken" label={t('setup.token')} rules={[{ required: true, message: t('setup.tokenRequired') }, { max: 4096, message: t('setup.tokenLength') }]} extra={<SetupTokenHelp />}>
          <Input.Password maxLength={4096} autoComplete="off" />
        </Form.Item>
        <Form.Item name="username" label={t('users.field.username')} rules={[{ required: true, message: t('users.field.usernameRequired') }, { min: 3, max: 64, message: t('setup.usernameLength') }]}><Input maxLength={64} autoComplete="username" /></Form.Item>
        <Form.Item name="password" label={t('users.field.password')} rules={[{ required: true, message: t('users.field.passwordRequired') }, { min: 6, max: 128, message: t('setup.passwordLength') }]}><Input.Password maxLength={128} autoComplete="new-password" /></Form.Item>
        <Form.Item name="email" label={t('users.field.email')} rules={[{ type: 'email', message: t('setup.emailInvalid') }, { max: 128, message: t('setup.emailLength') }]}><Input maxLength={128} autoComplete="email" /></Form.Item>
        <Form.Item name="externalUrl" label={t('setup.externalUrl')} extra={t('setup.externalUrlHintOptional')}
          rules={[{ type: 'url', message: t('setup.externalUrlInvalid') }]}>
          <Input placeholder="https://easyshell.example.com" maxLength={512} autoComplete="url" />
        </Form.Item>
        <Button type="primary" htmlType="submit" block loading={loading}>{t('setup.submit')}</Button>
      </Form>
    </div>
  </div>;
}
