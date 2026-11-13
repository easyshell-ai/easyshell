import { useRef, useState, useEffect } from 'react';
import { Alert, Button, Card, Form, Input, Typography, theme } from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { completeSetup, type SetupRequest } from '../../api/setup';
import { getSessionEpoch, sanitizeErrorMessage } from '../../api/request';

export default function Setup() {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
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
  return <div style={{ minHeight: '100vh', display: 'grid', placeItems: 'center', padding: 24, background: token.colorBgLayout }}>
    <Card style={{ width: '100%', maxWidth: 460 }}>
      <Typography.Title level={3}>{t('setup.title')}</Typography.Title>
      <Typography.Paragraph type="secondary">{t('setup.description')}</Typography.Paragraph>
      {error && <Alert type="error" showIcon title={error} style={{ marginBottom: 16 }} />}
      <Form layout="vertical" onFinish={submit} autoComplete="off" disabled={loading}>
        <Form.Item name="setupToken" label={t('setup.token')} rules={[{ required: true, message: t('setup.tokenRequired') }, { max: 4096, message: t('setup.tokenLength') }]} extra={t('setup.tokenHint')}><Input.Password maxLength={4096} autoComplete="off" /></Form.Item>
        <Form.Item name="username" label={t('users.field.username')} rules={[{ required: true, message: t('users.field.usernameRequired') }, { min: 3, max: 64, message: t('setup.usernameLength') }]}><Input maxLength={64} autoComplete="username" /></Form.Item>
        <Form.Item name="password" label={t('users.field.password')} rules={[{ required: true, message: t('users.field.passwordRequired') }, { min: 6, max: 128, message: t('setup.passwordLength') }]}><Input.Password maxLength={128} autoComplete="new-password" /></Form.Item>
        <Form.Item name="email" label={t('users.field.email')} rules={[{ type: 'email', message: t('setup.emailInvalid') }, { max: 128, message: t('setup.emailLength') }]}><Input maxLength={128} autoComplete="email" /></Form.Item>
        <Form.Item name="externalUrl" label={t('setup.externalUrl')} extra={t('setup.externalUrlHint')} rules={[{ required: true, message: t('setup.externalUrlRequired') }, { type: 'url', message: t('setup.externalUrlInvalid') }]}>
          <Input placeholder="https://easyshell.example.com" maxLength={512} autoComplete="url" />
        </Form.Item>
        <Button type="primary" htmlType="submit" block loading={loading}>{t('setup.submit')}</Button>
      </Form>
    </Card>
  </div>;
}
