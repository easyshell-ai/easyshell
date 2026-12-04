import { useEffect, useState } from 'react';
import { Button, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { getMcpAutoApproval, saveMcpAutoApproval } from '../../../api/autoApprove';

export default function McpAutoApprovalSwitch() {
  const { t } = useTranslation();
  const [enabled, setEnabled] = useState<boolean>();
  const [saving, setSaving] = useState(false);
  const [failed, setFailed] = useState(false);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    let active = true;
    void getMcpAutoApproval().then(response => {
      if (!active) return;
      if (response.code !== 200 || typeof response.data?.enabled !== 'boolean') throw new Error();
      setEnabled(response.data.enabled);
    }).catch(() => { if (active) setFailed(true); });
    return () => { active = false; };
  }, [attempt]);

  async function save(next: boolean) {
    setSaving(true);
    try {
      const response = await saveMcpAutoApproval(next);
      if (response.code !== 200 || typeof response.data?.enabled !== 'boolean') throw new Error();
      setEnabled(response.data.enabled);
    } catch {
      // A lost response can follow a committed change. Read the server value before allowing another write.
      setEnabled(undefined);
      setFailed(true);
    } finally {
      setSaving(false);
    }
  }

  const label = `MCP · ${t('workspace.autoApprove.title')}`;
  return <div className="workspace-auto-approve-header">
    <span>{label}</span>
    {failed ? <Button size="small" onClick={() => { setFailed(false); setAttempt(value => value + 1); }}>
      {t('common.retry')}
    </Button> : <Switch size="small" aria-label={label} checked={enabled === true} disabled={enabled === undefined}
      loading={saving} onChange={value => void save(value)} />}
  </div>;
}
