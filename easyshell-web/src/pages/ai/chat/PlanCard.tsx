import React, { lazy, Suspense, useMemo } from 'react';
import { Tag, Tooltip, theme } from 'antd';
import {
  ThunderboltOutlined,
  DesktopOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { StepStatusIcon } from './components';
import type { ExecutionPlan } from '../../../types';

const DagPlanView = lazy(() => import('./DagPlanView'));

interface PlanCardProps {
  plan: ExecutionPlan;
  currentStepIndex: number;
}

const RISK_COLORS: Record<string, string> = {
  LOW: 'green',
  MEDIUM: 'orange',
  HIGH: 'red',
};

const PlanCard: React.FC<PlanCardProps> = ({
  plan, currentStepIndex,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();

  const hasDagFeatures = useMemo(() =>
    plan.steps.some(s => (s.dependsOn && s.dependsOn.length > 0) || s.condition || s.checkpoint),
    [plan.steps]
  );

  if (hasDagFeatures) {
    return (
      <div style={{ marginBottom: 12 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
          <span style={{ fontWeight: 600, fontSize: 13 }}>{plan.summary}</span>
          {plan.estimatedRisk && (
            <Tag color={RISK_COLORS[plan.estimatedRisk] || 'default'}>
              {t(`plan.risk.${plan.estimatedRisk}`, plan.estimatedRisk)}
            </Tag>
          )}
        </div>
        <Suspense fallback={<div role="status">{t('common.loading')}</div>}>
          <DagPlanView plan={plan} currentStepIndex={currentStepIndex} />
        </Suspense>
      </div>
    );
  }

  return (
    <div style={{ marginBottom: 12 }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
        <span style={{ fontWeight: 600, fontSize: 13 }}>{plan.summary}</span>
        {plan.estimatedRisk && (
          <Tag color={RISK_COLORS[plan.estimatedRisk] || 'default'}>
            {t(`plan.risk.${plan.estimatedRisk}`, plan.estimatedRisk)}
          </Tag>
        )}
      </div>

      <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
        {plan.steps.map((step) => {
          const status = step.status || (step.index < currentStepIndex ? 'completed' : step.index === currentStepIndex ? 'running' : 'pending');
          const stepContent = (
            <div
              key={step.index}
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: 8,
                padding: '4px 8px',
                borderLeft: status === 'running' ? `3px solid ${token.colorPrimary}` : '3px solid transparent',
                borderRadius: 2,
                background: status === 'running' ? token.colorPrimaryBg : 'transparent',
                fontSize: 13,
                flexWrap: 'wrap',
              }}
            >
              <StepStatusIcon status={status} />
              <span style={{ color: token.colorTextTertiary, fontSize: 12, minWidth: 16 }}>#{step.index + 1}</span>
              <span style={{ flex: 1, minWidth: 0 }}>{step.description}</span>
              {step.parallelGroup != null && (
                <Tag color="blue" style={{ fontSize: 12, lineHeight: '16px', padding: '0 4px', margin: 0 }}>
                  <ThunderboltOutlined /> {t('plan.parallelGroup', { group: step.parallelGroup })}
                </Tag>
              )}
              {step.agent && (
                <span style={{
                  fontSize: 12,
                  padding: '1px 6px',
                  borderRadius: 4,
                  background: token.colorPrimaryBg,
                  color: token.colorPrimary,
                }}>
                  {step.agent}
                </span>
              )}
              {step.hosts && step.hosts.length > 0 && step.hosts.map(host => (
                <Tag key={host} style={{ fontSize: 12, lineHeight: '16px', padding: '0 4px', margin: 0 }} icon={<DesktopOutlined />}>
                  {host}
                </Tag>
              ))}
              {step.error && (
                <span style={{ fontSize: 12, color: token.colorError }}>{step.error}</span>
              )}
              {step.result && !step.error && (
                <span style={{ fontSize: 12, color: token.colorTextSecondary, maxWidth: 120, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                  {step.result}
                </span>
              )}
            </div>
          );

          if (step.rollbackHint) {
            return (
              <Tooltip key={step.index} title={`${t('plan.rollbackHint')}: ${step.rollbackHint}`} placement="right">
                {stepContent}
              </Tooltip>
            );
          }
          return <React.Fragment key={step.index}>{stepContent}</React.Fragment>;
        })}
      </div>

    </div>
  );
};

export default PlanCard;
