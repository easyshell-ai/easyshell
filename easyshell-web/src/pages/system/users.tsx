import { useState, useCallback } from 'react';
import {
  Card,
  Table,
  Button,
  Space,
  Modal,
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
import type { UserVO } from '../../types';
import { useListTools } from '../../components/common/useListTools';

const { Title, Text } = Typography;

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
  const [gateLoading, setGateLoading] = useState(false);
  const [gateError, setGateError] = useState('');
  const [createModalOpen, setCreateModalOpen] = useState(false);
  const [editModalOpen, setEditModalOpen] = useState(false);
  const [passwordModalOpen, setPasswordModalOpen] = useState(false);
  const [currentUser, setCurrentUser] = useState<UserVO | null>(null);
  const [createForm] = Form.useForm();
  const [editForm] = Form.useForm();
  const [passwordForm] = Form.useForm();

  /**
   * The setup token lives in React state only. A refresh or leaving the page discards it,
   * so the operator has to present the installation credential again.
   */
  const returnToGate = useCallback((code?: number) => {
    if (code !== 401 && code !== 403 && code !== 503) return false;
    setSetupToken('');
    setTokenVerified(false);
    setUsers([]);
    setCreateModalOpen(false);
    setEditModalOpen(false);
    setPasswordModalOpen(false);
    setCurrentUser(null);
    setGateError(t(code === 503 ? 'users.setupToken.notConfigured' : 'users.setupToken.invalid'));
    return true;
  }, [t]);

  const verifyToken = useCallback(async () => {
    const candidate = tokenInput.trim();
    if (!candidate) return;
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

  const handleCreate = async (values: { username: string; password: string; email?: string }) => {
    try {
      const res = await createUser(values, setupToken);
      if (res.code === 200) {
        message.success(t('users.createSuccess'));
        setCreateModalOpen(false);
        createForm.resetFields();
        fetchUsers();
      } else if (!returnToGate(res.code)) {
        message.error(res.message || t('users.createError'));
      }
    } catch {
      message.error(t('users.createError'));
    }
  };

  const handleEdit = async (values: { email?: string; status?: number }) => {
    if (!currentUser) return;
    try {
      const res = await updateUser(currentUser.id, values, setupToken);
      if (res.code === 200) {
        message.success(t('users.updateSuccess'));
        setEditModalOpen(false);
        editForm.resetFields();
        setCurrentUser(null);
        fetchUsers();
      } else if (!returnToGate(res.code)) {
        message.error(res.message || t('users.updateError'));
      }
    } catch {
      message.error(t('users.updateError'));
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

  const handleResetPassword = async (values: { newPassword: string }) => {
    if (!currentUser) return;
    try {
      const res = await resetUserPassword(currentUser.id, values, setupToken);
      if (res.code === 200) {
        message.success(t('users.resetSuccess'));
        setPasswordModalOpen(false);
        passwordForm.resetFields();
        setCurrentUser(null);
      } else if (!returnToGate(res.code)) {
        message.error(res.message || t('users.resetError'));
      }
    } catch {
      message.error(t('users.resetError'));
    }
  };

  const openEdit = (user: UserVO) => {
    setCurrentUser(user);
    editForm.setFieldsValue({
      email: user.email,
      status: user.status,
    });
    setEditModalOpen(true);
  };

  const openResetPassword = (user: UserVO) => {
    setCurrentUser(user);
    passwordForm.resetFields();
    setPasswordModalOpen(true);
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
              onClick={() => openEdit(record)}
            >
              {!isMobile && t('common.edit')}
            </Button>
          </Tooltip>
          <Tooltip title={isMobile ? t('users.resetPassword') : undefined}>
            <Button
              type="link"
              size="small"
              icon={<KeyOutlined />}
              onClick={() => openResetPassword(record)}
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
              <Button type="link" size="small" danger icon={<DeleteOutlined />}>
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
              onChange={(event) => setTokenInput(event.target.value)}
              onPressEnter={() => { void verifyToken(); }}
              placeholder={t('users.setupToken.placeholder')}
              autoComplete="off"
              aria-label={t('users.setupToken.placeholder')}
            />
            <Button
              type="primary"
              loading={gateLoading}
              disabled={!tokenInput.trim()}
              onClick={() => { void verifyToken(); }}
            >
              {t('users.setupToken.verify')}
            </Button>
          </div>
          {gateError && (
            <Alert
              style={{ marginTop: 16 }}
              type="error"
              showIcon
              message={gateError}
            />
          )}
        </Card>
      </div>
    );
  }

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
          onClick={() => {
            createForm.resetFields();
            setCreateModalOpen(true);
          }}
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

      <Modal
        title={t('users.createUser')}
        open={createModalOpen}
        onCancel={() => setCreateModalOpen(false)}
        footer={null}
        destroyOnClose
      >
        <Form form={createForm} layout="vertical" onFinish={handleCreate}>
          <Form.Item
            name="username"
            label={t('users.field.username')}
            rules={[
              { required: true, message: t('users.field.usernameRequired') },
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
            <Input.Password placeholder={t('users.field.passwordPlaceholder')} />
          </Form.Item>
          <Form.Item name="email" label={t('users.field.email')}>
            <Input placeholder={t('users.field.emailPlaceholder')} />
          </Form.Item>
          <Form.Item>
            <Space style={{ width: '100%', justifyContent: 'flex-end' }}>
              <Button onClick={() => setCreateModalOpen(false)}>{t('common.cancel')}</Button>
              <Button
                type="primary"
                htmlType="submit"
                >
                {t('common.create')}
              </Button>
            </Space>
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        title={t('users.editUser')}
        open={editModalOpen}
        onCancel={() => {
          setEditModalOpen(false);
          setCurrentUser(null);
        }}
        footer={null}
        destroyOnClose
      >
        <Form form={editForm} layout="vertical" onFinish={handleEdit}>
          <Form.Item name="email" label={t('users.field.email')}>
            <Input placeholder={t('users.field.emailPlaceholder')} />
          </Form.Item>
          <Form.Item name="status" label={t('users.field.status')}>
            <Select placeholder={t('users.field.statusPlaceholder')}>
              <Select.Option value={1}>{t('users.status.enabled')}</Select.Option>
              <Select.Option value={0}>{t('users.status.disabled')}</Select.Option>
            </Select>
          </Form.Item>
          <Form.Item>
            <Space style={{ width: '100%', justifyContent: 'flex-end' }}>
              <Button onClick={() => setEditModalOpen(false)}>{t('common.cancel')}</Button>
              <Button
                type="primary"
                htmlType="submit"
                >
                {t('common.save')}
              </Button>
            </Space>
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        title={t('users.resetPasswordTitle', { username: currentUser?.username ?? '' })}
        open={passwordModalOpen}
        onCancel={() => {
          setPasswordModalOpen(false);
          setCurrentUser(null);
        }}
        footer={null}
        destroyOnClose
      >
        <Form form={passwordForm} layout="vertical" onFinish={handleResetPassword}>
          <Form.Item
            name="newPassword"
            label={t('users.field.newPassword')}
            rules={[
              { required: true, message: t('users.field.newPasswordRequired') },
              { min: 6, message: t('users.field.passwordMin') },
            ]}
          >
            <Input.Password placeholder={t('users.field.newPasswordPlaceholder')} />
          </Form.Item>
          <Form.Item>
            <Space style={{ width: '100%', justifyContent: 'flex-end' }}>
              <Button onClick={() => setPasswordModalOpen(false)}>{t('common.cancel')}</Button>
              <Button
                type="primary"
                htmlType="submit"
                >
                {t('users.resetPassword')}
              </Button>
            </Space>
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default Users;
