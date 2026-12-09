import { useState } from 'react';
import { Form, Input, Button, message, theme } from 'antd';
import { UserOutlined, LockOutlined } from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { useResponsive } from '../../hooks/useResponsive';
import { login } from '../../api/auth';
import { getSessionEpoch, setToken } from '../../api/request';
import type { LoginRequest } from '../../types';
import { AuthBrand, AuthPreferences } from '../../components/common/AuthPreferences';
import './auth.css';

const Login: React.FC = () => {
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();

  const onFinish = async (values: LoginRequest) => {
    const epoch = getSessionEpoch();
    setLoading(true);
    try {
      const res = await login(values);
      if (epoch !== getSessionEpoch()) return;
      if (res.code === 200 && res.data) {
        // Access token only: kept in sessionStorage so it dies with the tab, and the
        // refresh token is never persisted in the browser (see api/request.ts).
        setToken(res.data.accessToken);
        message.success(t('login.success'));
        navigate('/');
      } else {
        message.error(res.message || t('login.failed'));
      }
    } catch (error) {
      if (epoch !== getSessionEpoch()) return;
      // The API now answers with a real 401/403/429, so surface the reason instead of a
      // generic "check your input" message.
      const status = (error as { response?: { status?: number; data?: { message?: string } } })?.response;
      if (status?.status === 429) {
        message.error(t('login.tooManyAttempts'));
      } else if (status?.data?.message) {
        message.error(status.data.message);
      } else {
        message.error(t('login.errorCheck'));
      }
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="auth-screen" style={{ background: token.colorBgLayout }}>
      <div className="auth-preferences-wrap"><AuthPreferences /></div>
      <div className="auth-card" style={{ padding: isMobile ? '28px 22px' : '36px 32px' }}>
        <AuthBrand subtitle="EasyShell for AI. AI for Humans." />

        <Form onFinish={onFinish} size="large" autoComplete="off">
          <Form.Item name="username" rules={[{ required: true, message: t('login.usernameRequired') }]}>
            <Input
              prefix={<UserOutlined style={{ color: token.colorTextQuaternary }} />}
              placeholder={t('login.username')}
            />
          </Form.Item>
          <Form.Item name="password" rules={[{ required: true, message: t('login.passwordRequired') }]}>
            <Input.Password
              prefix={<LockOutlined style={{ color: token.colorTextQuaternary }} />}
              placeholder={t('login.password')}
            />
          </Form.Item>
          <Form.Item style={{ marginBottom: 0, marginTop: 8 }}>
            <Button
              type="primary"
              htmlType="submit"
              block
              loading={loading}
              style={{ height: 40, borderRadius: 8, fontSize: 14, fontWeight: 500 }}
            >
              {t('login.submit')}
            </Button>
          </Form.Item>
        </Form>

        <div className="auth-copyright">{t('login.copyright')}</div>
      </div>
    </div>
  );
};

export default Login;
