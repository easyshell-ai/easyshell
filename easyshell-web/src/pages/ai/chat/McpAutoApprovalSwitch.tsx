import { Button, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { useMcpApproval } from '../../../hooks/useAutoApprovePolicy';
import approvalLabels from '../../../i18n/approvalScope.json';
import { normalizeLanguage } from '../../../i18n/localeResources';

export default function McpAutoApprovalSwitch({ sessionId }: { sessionId: string }) {
  const { t, i18n } = useTranslation();
  const { mcp, failed: error } = approvalLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const { data, saving, failed, reload, save } = useMcpApproval(sessionId);
  return <div className="workspace-auto-approve-mcp">
    <div className="workspace-auto-approve-header">
      <span>{mcp}</span>
      {failed ? <Button size="small" onClick={reload}>{t('common.retry')}</Button>
        : <Switch size="small" aria-label={mcp} checked={data?.enabled === true} disabled={!data || saving}
          loading={saving} onChange={enabled => { if (data) void save({ enabled, version: data.version }); }} />}
    </div>
    {failed && <p role="status" className="workspace-auto-approve-hint">{error}</p>}
  </div>;
}
