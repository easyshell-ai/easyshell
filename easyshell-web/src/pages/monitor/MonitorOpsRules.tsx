import { Alert, Button, Empty, Select } from 'antd';
import { Link, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { listOpsPlans } from '../../api/aiOps';
import { useOpsResource } from '../../hooks/useOpsResource';
import { opsPlanPath, readOpsPlansPage } from '../../router/paths';

export default function MonitorOpsRules() {
  const { t } = useTranslation();
  const plans = useOpsResource(listOpsPlans, 15000);
  const [params, setParams] = useSearchParams();
  const planId = Number(params.get('planId')) || undefined;
  const selected = planId ?? (plans.data?.length === 1 ? plans.data[0].id : undefined);
  const plan = plans.data?.find(item => item.id === selected);
  return <div className="ops-stack">
    {plans.error && <Alert type="error" showIcon title={t('aiOps.plansUnavailable')}
      action={<Button onClick={plans.reload}>{t('common.retry')}</Button>} />}
    {plans.data?.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('aiOps.noPlans')} />}
    {(plans.loading || !!plans.data?.length) && <Select value={selected} onChange={id => {
      const next = new URLSearchParams(params);
      next.set('planId', String(id));
      setParams(next, { replace: true });
    }}
      aria-label={t('aiOps.plan')} placeholder={t('aiOps.plan')} loading={plans.loading} style={{ width: 'min(320px, 100%)' }}
      showSearch={{ optionFilterProp: 'label' }}
      options={(plans.data ?? []).map(plan => ({ value: plan.id, label: plan.name }))} />}
    {selected != null && !plan && plans.data && !plans.error && <Alert type="warning" showIcon title={t('aiOps.referenceUnavailable')} />}
    {plan && !plans.stale && <Link to={opsPlanPath(plan.id, 'rules', readOpsPlansPage(params))}>
      {t('aiOps.planView.wakeRules')}
    </Link>}
  </div>;
}
