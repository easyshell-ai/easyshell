import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Popconfirm, Space, Table, Tag } from 'antd';
import { PlusOutlined, ReloadOutlined, RightOutlined, ThunderboltOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { listOpsPlans, type OpsPlan } from '../../api/aiOps';
import HelpTip from '../../components/common/HelpTip';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useMediaQuery } from '../../hooks/useResponsive';
import { opsPlanPath, opsSetupChatPath, readOpsPlansPage } from '../../router/paths';
import OpsPlanEditor from './OpsPlanEditor';
import OpsCompactList, { opsListPageSize } from './OpsCompactList';
import { activePlanStates, configurationStatus, newConfigurationSession, planOwnerId, useOpsPlanActions } from './opsPlanActions';
import './ops-plan-detail.css';

export default function OpsPlans() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const mobile = useMediaQuery('(max-width: 991px)');
  const plans = useOpsResource(listOpsPlans, 5000);
  const [editor, setEditor] = useState<{ plan: OpsPlan | null }>();
  const [params, setParams] = useSearchParams();
  const requestedPage = readOpsPlansPage(params);
  const page = plans.data ? Math.min(requestedPage, Math.max(1, Math.ceil(plans.data.length / opsListPageSize))) : requestedPage;
  const { run, remove, runningId, setupAction, error } = useOpsPlanActions(plans.reload,
    plans.data?.some(plan => planOwnerId(plan) != null) ?? false, undefined, page);
  const setPage = useCallback((nextPage: number, replace = false) => {
    setParams(previous => {
      const next = new URLSearchParams(previous);
      if (nextPage > 1) next.set('plansPage', String(nextPage));
      else next.delete('plansPage');
      return next;
    }, { replace });
  }, [setParams]);
  useEffect(() => {
    if (!plans.error && page !== requestedPage) setPage(page, true);
  }, [page, plans.error, requestedPage, setPage]);

  const planLink = (plan: OpsPlan) => <Link className="ops-plan-list-link" to={opsPlanPath(plan.id, undefined, page)}>
    <span>{plan.name}</span><RightOutlined aria-hidden />
  </Link>;
  const enabledTag = (plan: OpsPlan) => <Tag>{t(plan.enabled ? 'monitor.enabled' : 'aiOps.paused')}</Tag>;
  const statusTag = (plan: OpsPlan) => {
    const status = configurationStatus(plan);
    if (plan.autoConfigure === false && !activePlanStates.has(status ?? '')) return <Tag>{t('aiOps.manualSetup')}</Tag>;
    return status ? <Tag color={activePlanStates.has(status) ? 'processing' : status === 'FAILED' ? 'error' : undefined}>
      {t(`aiOps.status.${status}`, { defaultValue: status })}
    </Tag> : '—';
  };
  const rulesLink = (plan: OpsPlan) => <Link to={opsPlanPath(plan.id, 'rules', page)}>{t('aiOps.planView.wakeRules')}</Link>;
  const actions = (plan: OpsPlan) => {
    const { label, blocked } = setupAction(plan);
    const issue = plans.error ? 'aiOps.plansUnavailable' : blocked;
    return <>
      <span title={issue ? t(issue) : undefined}>
        <Button size="small" icon={<ThunderboltOutlined />} loading={runningId === plan.id}
          disabled={!!issue || runningId != null} onClick={() => void run(plan)}>{t(label)}</Button>
      </span>
      <Button size="small" onClick={() => setEditor({ plan })}>{t('common.edit')}</Button>
      <Popconfirm title={t('aiOps.deletePlan')} okText={t('common.delete')} cancelText={t('common.cancel')} onConfirm={() => remove(plan.id)}>
        <Button size="small" type="text" danger>{t('common.delete')}</Button>
      </Popconfirm>
    </>;
  };
  const scope = (plan: OpsPlan) => plan.targetType == null ? t('aiOps.networkOnly')
    : `${t(plan.targetType === 'cluster' ? 'aiOps.clusters' : 'aiOps.hosts')} · ${plan.targetIds.length}`;

  return <div className="ops-stack">
    <div className="ops-work-toolbar ops-plan-toolbar">
      <HelpTip interactive title={t('aiOps.planHint')} ariaLabel={t('header.help')} placement="bottom" />
      <div className="ops-toolbar-actions">
        <Button type="primary" icon={<PlusOutlined />} onClick={() => setEditor({ plan: null })}>{t('aiOps.newPlan')}</Button>
        <Button icon={<ReloadOutlined />} onClick={plans.reload}>{t('common.refresh')}</Button>
      </div>
    </div>
    {plans.error && <Alert showIcon type="error" title={t('aiOps.plansUnavailable')}
      action={<Button onClick={plans.reload}>{t('common.retry')}</Button>} />}
    {error && <Alert showIcon type="error" title={error} />}
    {mobile ? <OpsCompactList items={plans.data ?? []} loading={plans.loading} empty={t('aiOps.noPlans')}
      page={page} onPageChange={setPage}
      itemKey={plan => plan.id} renderItem={plan => <article className="ops-record">
        <div className="ops-record-main">{planLink(plan)}{enabledTag(plan)}</div>
        <div className="ops-record-meta">
          <span>{scope(plan)}</span>
          {!!plan.probeIds.length && <span>{t('aiOps.planView.networkChecks')} · {plan.probeIds.length}</span>}
          <span className="ops-labeled-status">{t('aiOps.setupProgress')}: {statusTag(plan)}</span>
        </div>
        <p className="ops-record-preview">{plan.objective}</p>
        <div className="ops-record-actions">{rulesLink(plan)}{actions(plan)}</div>
      </article>} /> : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<OpsPlan> rowKey="id" loading={plans.loading} dataSource={plans.data ?? []} scroll={{ x: 970 }}
        locale={{ emptyText: t('aiOps.noPlans') }}
        pagination={{ current: page, pageSize: opsListPageSize, showSizeChanger: false, onChange: nextPage => setPage(nextPage) }} columns={[
          { title: t('aiOps.name'), render: (_, plan) => planLink(plan) },
          { title: t('aiOps.objective'), dataIndex: 'objective', ellipsis: true },
          { title: t('aiOps.statusLabel'), width: 100, render: (_, plan) => enabledTag(plan) },
          { title: t('aiOps.setupProgress'), width: 145, render: (_, plan) => statusTag(plan) },
          { title: t('aiOps.planView.wakeRules'), width: 150, render: (_, plan) => rulesLink(plan) },
          { title: t('common.actions'), width: 260, render: (_, plan) => <Space wrap>{actions(plan)}</Space> },
        ]} />
    </Card>}
    {editor && <OpsPlanEditor plan={editor.plan} close={() => setEditor(undefined)} saved={plan => {
      const setupSession = newConfigurationSession(editor.plan, plan);
      setEditor(undefined);
      if (setupSession) navigate(opsSetupChatPath(setupSession, plan.id, page));
      else if (!editor.plan || (editor.plan.autoConfigure !== false && plan.autoConfigure === false)) {
        navigate(opsPlanPath(plan.id, plan.autoConfigure === false ? 'rules' : undefined, page));
      }
      else plans.reload();
    }} />}
  </div>;
}
