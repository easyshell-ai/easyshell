import { useCallback, useState } from 'react';
import { Alert, Button, Form, Modal, Select, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { assignExtension, type Extension } from '../../api/extensions';
import { getUserDirectory } from '../../api/system';
import { checked, failureMessage, useRemote } from './remote';

export default function ExtensionGrant({ extension, onClose, onSaved }: {
  extension: Extension; onClose: () => void; onSaved: () => void;
}) {
  const { t } = useTranslation();
  const loadUsers = useCallback(async () => checked(await getUserDirectory(), t('knowledge.usersLoadFailed')), [t]);
  const users = useRemote(loadUsers, true, t('knowledge.usersLoadFailed'));
  const [userId, setUserId] = useState<number>();
  const [assigned, setAssigned] = useState<boolean>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');

  async function save() {
    if (userId === undefined || assigned === undefined) return;
    setSaving(true);
    setError('');
    try {
      checked(await assignExtension(extension.id, userId, assigned), t('knowledge.assignmentFailed'));
      message.success(t('common.success'));
      onSaved();
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.assignmentFailed')));
    } finally {
      setSaving(false);
    }
  }

  return <Modal open title={`${t('knowledge.manageAccess')} · ${extension.name}`} onCancel={() => !saving && onClose()}
    onOk={() => void save()} okText={t('common.save')} confirmLoading={saving}
    okButtonProps={{ disabled: userId === undefined || assigned === undefined || users.loading || !!users.error }}>
    {(users.error || error) && <Alert showIcon type="error" title={users.error || error}
      action={users.error && <Button size="small" onClick={() => void users.reload()}>{t('common.retry')}</Button>} />}
    <Form layout="vertical" disabled={saving}>
      <Form.Item label={t('knowledge.assignUser')} htmlFor="knowledge-grant-user">
        <Select id="knowledge-grant-user" loading={users.loading} value={userId} onChange={setUserId}
          options={users.data?.map(user => ({ value: user.id, label: user.username }))} />
      </Form.Item>
      <Form.Item label={t('knowledge.accessAction')} htmlFor="knowledge-grant-action">
        <Select id="knowledge-grant-action" value={assigned === undefined ? undefined : String(assigned)}
          onChange={value => setAssigned(value === 'true')} options={[
            { value: 'true', label: t('knowledge.grantAccess') },
            { value: 'false', label: t('knowledge.revokeAccess') },
          ]} />
      </Form.Item>
    </Form>
  </Modal>;
}
