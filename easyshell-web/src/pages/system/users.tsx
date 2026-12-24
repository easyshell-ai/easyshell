import { useState, useCallback, useRef } from 'react';
import {
  Card,
  Table,
  Button,
  Space,
  Form,
  Input,
  Select,
  message,
  Popconfirm,
  Typography,
  Badge,
  Alert,
  theme,
  Tooltip,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  PlusOutlined,
  EditOutlined,
  DeleteOutlined,
  KeyOutlined,
  UserOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { useResponsive } from '../../hooks/useResponsive';
import {
  getUserList,
  createUser,
  updateUser,
  deleteUser,
  resetUserPassword,
} from '../../api/system';
import type { ApiResponse, PasswordResetRequest, UserCreateRequest, UserUpdateRequest, UserVO } from '../../types';
import { useListTools } from '../../components/common/useListTools';
import FormModal from '../../components/form/FormModal';

const { Title, Text } = Typography;

type UserEditor = { kind: 'create' } | { kind: 'edit' | 'reset'; user: UserVO };

const Users: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const [users, setUsers] = useState<UserVO[]>([]);
  const [loading, setLoading] = useState(false);
  const tools = useListTools(users, [
    { key: 'username', label: t('users.col.username'), value: user => user.username },
    { key: 'email', label: t('users.col.email'), value: user => user.email },
    { key: 'status', label: t('users.col.status'), value: user => user.status, options: [
      { value: '1', label: t('users.status.enabled') }, { value: '0', label: t('users.status.disabled') },
    ] },
    { key: 'lastLoginAt', label: t('users.col.lastLogin'), value: user => user.lastLoginAt, date: true },
    { key: 'createdAt', label: t('users.col.createdAt'), value: user => user.createdAt, date: true },
  ]);
  const [setupToken, setSetupToken] = useState('');
  const [tokenInput, setTokenInput] = useState('');
  const [tokenVerified, setTokenVerified] = useState(false);
  const verifying = useRef(false);
  const [gateLoading, setGateLoading] = useState(false);
  const [gateError, setGateError] = useState('');
  const [editor, setEditor] = useState<UserEditor | null>(null);
  const [dirty, setDirty] = useState(false);
  const [saving, setSaving] = useState(false);
  const submitting = useRef(false);

  /**
   * The setup token lives in React state only. A refresh or leaving the page discards it,
   * so the operator has to present the installation credential again.
   */
  const returnToGate = useCallback((code?: number) => {
    if (code !== 401 && code !== 403 && code !== 503) return false;
    setSetupToken('');
    setTokenVerified(false);
    setUsers([]);
    setEditor(null);
    setDirty(false);
    setGateError(t(code === 503 ? 'users.setupToken.notConfigured' : 'users.setupToken.invalid'));
    return true;
  }, [t]);

  const verifyToken = useCallback(async () => {
    const candidate = tokenInput.trim();
    if (!candidate || verifying.current) return;
    verifying.current = true;
    setGateLoading(true);
    setGateError('');
    try {
      const res = await getUserList(candidate);
      if (res.code === 200) {
        const list = res.data || [];
        setUsers(list);
        setSetupToken(candidate);
        setTokenInput('');
        setTokenVerified(true);
      } else if (res.code === 403) {
        setGateError(t('users.setupToken.invalid'));
      } else if (res.code === 503) {
        setGateError(t('users.setupToken.notConfigured'));
      } else {
        setGateError(t('users.fetchError'));
      }
    } catch {
      setGateError(t('users.fetchError'));
    } finally {
      verifying.current = false;
      setGateLoading(false);
    }
  }, [tokenInput, t]);

  const fetchUsers = useCallback(() => {
    if (!setupToken) return;
    setLoading(true);
    getUserList(setupToken)
      .then((res) => {
        if (res.code === 200) {
          const list = res.data || [];
          setUsers(list);
        } else if (!returnToGate(res.code)) {
          message.error(t('users.fetchError'));
        }
      })
      .catch(() => message.error(t('users.fetchError')))
      .finally(() => setLoading(false));
  }, [setupToken, returnToGate, t]);

  const save = async (request: () => Promise<ApiResponse<unknown>>) => {
    if (!editor || submitting.current) return;
    submitting.current = true;
    setSaving(true);
    const action = editor.kind === 'edit' ? 'update' : editor.kind;
    try {
      const res = await request();
      if (res.code === 200) {
        message.success(t(`users.${action}Success`));
        setEditor(null);
        setDirty(false);
        if (editor.kind !== 'reset') fetchUsers();
      } else if (!returnToGate(res.code)) {
        message.error(res.message || t(`users.${action}Error`));
      }
    } catch {
      message.error(t(`users.${action}Error`));
    } finally {
      submitting.current = false;
      setSaving(false);
    }
  };

  const handleDelete = async (id: number) => {
    try {
      const res = await deleteUser(id, setupToken);
      if (res.code === 200) {
        message.success(t('users.deleteSuccess'));
        fetchUsers();
      } else if (!returnToGate(res.code)) {
        message.error(res.message || t('users.deleteError'));
      }
    } catch {
      message.error(t('users.deleteError'));
    }
  };

  const columns: ColumnsType<UserVO> = [
    {
      title: t('users.col.username'),
      dataIndex: 'username',
      key: 'username',
      render: (text: string) => (
        <Space>
          <UserOutlined style={{ color: token.colorPrimary }} />
          <span style={{ fontWeight: 500 }}>{text}</span>
        </Space>
      ),
    },
    {
      title: t('users.col.email'),
      dataIndex: 'email',
      key: 'email',
      responsive: ['md'],
      render: (text: string) => text || '-',
    },
    {
      title: t('users.col.status'),
      dataIndex: 'status',
      key: 'status',
      width: 80,
      render: (status: number) =>
        status === 1 ? (
          <Badge status="success" text={<span style={{ color: token.colorText }}>{t('users.status.enabled')}</span>} />
        ) : (
          <Badge status="error" text={<span style={{ color: token.colorText }}>{t('users.status.disabled')}</span>} />
        ),
    },
    {
      title: t('users.col.lastLogin'),
      dataIndex: 'lastLoginAt',
      key: 'lastLoginAt',
      width: 160,
      responsive: ['lg'],
      render: (v: string) => (v ? dayjs(v).format('YYYY-MM-DD HH:mm') : '-'),
    },
    {
      title: t('users.col.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 160,
      responsive: ['lg'],
      render: (v: string) => (v ? dayjs(v).format('YYYY-MM-DD HH:mm') : '-'),
    },
    {
      title: t('users.col.actions'),
      key: 'actions',
      width: isMobile ? 120 : 200,
      fixed: isMobile ? 'right' : undefined,
      render: (_, record) => (
        <Space size="small" wrap={isMobile}>
          <Tooltip title={isMobile ? t('common.edit') : undefined}>
            <Button
              type="link"
              size="small"
              icon={<EditOutlined />}
              aria-label={t('common.edit')}
              onClick={() => setEditor({ kind: 'edit', user: record })}
            >
              {!isMobile && t('common.edit')}
            </Button>
          </Tooltip>
          <Tooltip title={isMobile ? t('users.resetPassword') : undefined}>
            <Button
              type="link"
              size="small"
              icon={<KeyOutlined />}
              aria-label={t('users.resetPassword')}
              onClick={() => setEditor({ kind: 'reset', user: record })}
            >
              {!isMobile && t('users.resetPassword')}
            </Button>
          </Tooltip>
          <Popconfirm
            title={t('users.confirmDelete')}
            onConfirm={() => handleDelete(record.id)}
            okText={t('common.confirm')}
            cancelText={t('common.cancel')}
          >
            <Tooltip title={isMobile ? t('common.delete') : undefined}>
              <Button type="link" size="small" danger icon={<DeleteOutlined />} aria-label={t('common.delete')}>
                {!isMobile && t('common.delete')}
              </Button>
            </Tooltip>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  if (!tokenVerified) {
    return (
      <div>
        <Title level={4} className="settings-page-title" style={{ margin: 0, color: token.colorText, marginBottom: 16 }}>
          {t('users.title')}
        </Title>
        <Card className="users-gate-panel">
          <Title level={5} style={{ marginTop: 0, color: token.colorText }}>
            {t('users.setupToken.title')}
          </Title>
          <Text type="secondary">{t('users.setupToken.hint')}</Text>
          <div style={{ display: 'flex', gap: 8, marginTop: 16, flexWrap: isMobile ? 'wrap' : 'nowrap' }}>
            <Input.Password
              value={tokenInput}
              disabled={gateLoading}
              onChange={(event) => { setTokenInput(event.target.value); setGateError(''); }}
              onPressEnter={() => { void verifyToken(); }}
              placeholder={t('users.setupToken.placeholder')}
              autoComplete="off"
              aria-label={t('users.setupToken.placeholder')}
              aria-invalid={!!gateError}
              aria-describedby={gateError ? 'setup-token-error' : undefined}
            />
            <Button
              type="primary"
              loading={gateLoading}
              disabled={gateLoading || !tokenInput.trim()}
              onClick={() => { void verifyToken(); }}
            >
              {t('users.setupToken.verify')}
            </Button>
          </div>
          {gateError && (
            <Alert
              id="setup-token-error"
              style={{ marginTop: 16 }}
              type="error"
              showIcon
              title={gateError}
            />
          )}
        </Card>
      </div>
    );
  }

  const formProps = {
    name: 'user-editor',
    layout: 'vertical' as const,
    disabled: saving,
    scrollToFirstError: { focus: true },
    onValuesChange: () => setDirty(true),
  };
  const emailField = (
    <Form.Item
      name="email"
      label={t('users.field.email')}
      rules={[
        {
          type: 'email', message: t('setup.emailInvalid'),
          // Status changes must still work for accounts with legacy addresses.
          transform: value => editor?.kind === 'edit' && value === editor.user.email ? undefined : value,
        },
        { max: 128, message: t('setup.emailLength') },
      ]}
    >
      <Input inputMode="email" autoComplete="email" placeholder={t('users.field.emailPlaceholder')} />
    </Form.Item>
  );

  return (
    <div>
      <div style={{ 
        marginBottom: 16, 
        display: 'flex', 
        justifyContent: 'space-between', 
        alignItems: 'center',
        flexWrap: isMobile ? 'wrap' : 'nowrap',
        gap: 8,
      }}>
        <Title level={4} className="settings-page-title" style={{ margin: 0, color: token.colorText }}>
          {t('users.title')}
        </Title>
        <Button
          type="primary"
          size={isMobile ? 'small' : 'middle'}
          icon={<PlusOutlined />}
          onClick={() => setEditor({ kind: 'create' })}
        >
          {t('users.createUser')}
        </Button>
      </div>

      {tools.toolbar}
      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<UserVO>
          className="ops-table"
          columns={columns.map(column => ({ ...column, ...tools.column(String(column.key)) }))}
          dataSource={tools.rows}
          rowKey="id"
          loading={loading}
          scroll={{ x: isMobile ? 600 : undefined }}
          size={isMobile ? 'small' : 'middle'}
          pagination={{
            pageSize: 20,
            showTotal: isMobile ? undefined : (total) => t('common.total', { count: total }),
            size: isMobile ? 'small' : undefined,
          }}
        />
      </Card>

      <FormModal
        title={editor?.kind === 'reset' ? t('users.resetPasswordTitle', { username: editor.user.username })
          : t(editor?.kind === 'edit' ? 'users.editUser' : 'users.createUser')}
        width={520}
        open={!!editor}
        busy={saving}
        dirty={dirty}
        onCancel={() => {
          if (submitting.current) return;
          setEditor(null);
          setDirty(false);
        }}
        okText={t(editor?.kind === 'reset' ? 'users.resetPassword' : editor?.kind === 'edit' ? 'common.save' : 'common.create')}
        okButtonProps={{ htmlType: 'submit', form: formProps.name }}
        cancelText={t('common.cancel')}
        destroyOnHidden
      >
        {editor?.kind === 'create' && (
          <Form<UserCreateRequest> {...formProps} onFinish={values => save(() => createUser(values, setupToken))}>
            <Form.Item
              name="username"
              label={t('users.field.username')}
              rules={[
                { required: true, whitespace: true, message: t('users.field.usernameRequired') },
                { min: 3, max: 50, message: t('users.field.usernameLength') },
              ]}
            >
              <Input placeholder={t('users.field.usernamePlaceholder')} />
            </Form.Item>
            <Form.Item
              name="password"
              label={t('users.field.password')}
              rules={[
                { required: true, message: t('users.field.passwordRequired') },
                { min: 6, message: t('users.field.passwordMin') },
              ]}
            >
              <Input.Password autoComplete="new-password" placeholder={t('users.field.passwordPlaceholder')} />
            </Form.Item>
            {emailField}
          </Form>
        )}
        {editor?.kind === 'edit' && (
          <Form<UserUpdateRequest>
            {...formProps}
            initialValues={{ email: editor.user.email, status: editor.user.status }}
            onFinish={values => save(() => updateUser(editor.user.id, values, setupToken))}
          >
            {emailField}
            <Form.Item name="status" label={t('users.field.status')}>
              <Select placeholder={t('users.field.statusPlaceholder')}>
                <Select.Option value={1}>{t('users.status.enabled')}</Select.Option>
                <Select.Option value={0}>{t('users.status.disabled')}</Select.Option>
              </Select>
            </Form.Item>
          </Form>
        )}
        {editor?.kind === 'reset' && (
          <Form<PasswordResetRequest>
            {...formProps}
            onFinish={values => save(() => resetUserPassword(editor.user.id, values, setupToken))}
          >
            <Form.Item
              name="newPassword"
              label={t('users.field.newPassword')}
              rules={[
                { required: true, message: t('users.field.newPasswordRequired') },
                { min: 6, message: t('users.field.passwordMin') },
              ]}
            >
              <Input.Password autoComplete="new-password" placeholder={t('users.field.newPasswordPlaceholder')} />
            </Form.Item>
          </Form>
        )}
      </FormModal>
    </div>
  );
};

export default Users;
