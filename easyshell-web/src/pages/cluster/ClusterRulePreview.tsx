import { useCallback } from 'react';
import { Alert, Button, Collapse, Space, Tag, Typography } from 'antd';
import {
  CalendarOutlined,
  CheckCircleOutlined,
  ClockCircleOutlined,
  RollbackOutlined,
  TagsOutlined,
  TeamOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';
import { getClusterRulePreviewHosts } from '../../api/clusterRules';
import type { ClusterCustomField, TagVO } from '../../types';
import type { RuleDraft, RuleImpact, RulePreview } from '../../types/clusterRules';
import RuleHostResults from './RuleHostResults';
import { RuleConditions } from './RuleIndicators';
import { formatRuleTime, hasShellCondition, scheduleLabel } from './rulePresentation';

const impacts: { impact: RuleImpact; count: keyof RulePreview['counts']; tone?: string; prefix: string }[] = [
  { impact: 'ADD', count: 'add', tone: 'success', prefix: '+' },
  { impact: 'REMOVE', count: 'remove', tone: 'error', prefix: '-' },
  { impact: 'RETAIN', count: 'retain', prefix: '' },
  { impact: 'UNKNOWN', count: 'unknown', tone: 'warning', prefix: '?' },
];

function ImpactHosts({ previewId, impact }: { previewId: string; impact: RuleImpact }) {
  const load = useCallback((page: number, size: number, signal: AbortSignal) =>
    getClusterRulePreviewHosts(previewId, impact, page, size, signal), [impact, previewId]);
  return <RuleHostResults load={load} />;
}

export default function ClusterRulePreview({ draft, preview, tags, memberCount, currentFields, disabled, publishing, uncertain, onBack, onPublish }: {
  draft: RuleDraft;
  preview: RulePreview;
  tags: TagVO[];
  memberCount: number;
  currentFields: ClusterCustomField[];
  disabled: boolean;
  publishing: boolean;
  uncertain: boolean;
  onBack: () => void;
  onPublish: () => void;
}) {
  const { t, i18n } = useTranslation();
  const { zone } = draft.schedule;
  const removedFields = draft.customFields ? currentFields.filter(field => !draft.customFields?.some(next => next.id === field.id)) : [];
  const futureFields = draft.customFields?.map(field => ({ key: field.key, label: field.label }))
    ?? currentFields.map(field => ({ key: String(field.id), label: field.label }));
  const publishLabel = t(uncertain ? 'ruleCluster.retryConfirmation' : 'ruleCluster.publish');

  return <div className="cluster-rule-stack">
    <Alert
      type="info"
      showIcon
      title={t('ruleCluster.previewOnly')}
      description={t(hasShellCondition(draft.rule) ? 'clusterCustomRule.shellScheduleNotice' : 'ruleCluster.previewHint')}
    />
    {removedFields.length > 0 && (
      <Alert
        type="warning"
        showIcon
        title={t('ruleCluster.fieldsRemoved')}
        description={t('ruleCluster.fieldsRemovedHint', { fields: removedFields.map(field => field.label).join(', ') })}
      />
    )}

    <div className="cluster-rule-split">
      <div className="cluster-rule-stack">
        <section className="cluster-rule-section-card">
          <div className="cluster-rule-section-head">
            <span className="cluster-rule-section-title">{t('ruleCluster.proposed')}</span>
          </div>
          <div className="cluster-rule-section-body">
            <div>
              <Typography.Title level={5} style={{ margin: 0 }}>{draft.name}</Typography.Title>
              {draft.description && (
                <Typography.Text type="secondary" style={{ fontSize: 12.5 }}>{draft.description}</Typography.Text>
              )}
            </div>
            <RuleConditions rule={draft.rule} tags={tags} />

            <dl className="cluster-meta-list" style={{ paddingTop: 12, borderTop: '1px solid var(--es-color-border-secondary)' }}>
              <div className="cluster-meta-item">
                <span className="cluster-meta-icon" aria-hidden><ClockCircleOutlined /></span>
                <div className="cluster-meta-content">
                  <dt>{t('ruleCluster.schedule.title')}</dt>
                  <dd>{scheduleLabel(t, draft.schedule, i18n.language)}</dd>
                </div>
              </div>
              <div className="cluster-meta-item">
                <span className="cluster-meta-icon" aria-hidden><TeamOutlined /></span>
                <div className="cluster-meta-content">
                  <dt>{t('ruleCluster.currentRoster')}</dt>
                  <dd>{memberCount}</dd>
                </div>
              </div>
              <div className="cluster-meta-item">
                <span className="cluster-meta-icon" aria-hidden><CalendarOutlined /></span>
                <div className="cluster-meta-content">
                  <dt>{t('ruleCluster.evaluatedAt')}</dt>
                  <dd>{formatRuleTime(preview.evaluatedAt, i18n.language, zone)}</dd>
                </div>
              </div>
              <div className="cluster-meta-item">
                <span className="cluster-meta-icon" aria-hidden><ClockCircleOutlined /></span>
                <div className="cluster-meta-content">
                  <dt>{t('ruleCluster.nextRefresh')}</dt>
                  <dd>{formatRuleTime(preview.nextRefreshAt, i18n.language, zone)}</dd>
                </div>
              </div>
            </dl>

            {draft.execution === 'TAKE_OVER' && (
              <div className="cluster-workspace-note">{t('ruleCluster.takeOverConfirm')}</div>
            )}

            {(draft.customFields !== undefined || Object.keys(draft.autoAddFieldValues).length > 0) && futureFields.length > 0 && (
              <div style={{ paddingTop: 12, borderTop: '1px solid var(--es-color-border-secondary)' }}>
                <Typography.Text strong style={{ display: 'block', marginBottom: 10 }}>
                  {t('ruleCluster.joinDefaults')}
                </Typography.Text>
                <dl className="cluster-meta-list">
                  {futureFields.map(field => {
                    const value = draft.autoAddFieldValues[field.key];
                    return (
                      <div key={field.key} className="cluster-meta-item">
                        <span className="cluster-meta-icon" aria-hidden><TagsOutlined /></span>
                        <div className="cluster-meta-content">
                          <dt>{field.label}</dt>
                          <dd>{(Array.isArray(value) ? value.join(', ') : value) || '—'}</dd>
                        </div>
                      </div>
                    );
                  })}
                </dl>
              </div>
            )}
          </div>
        </section>
      </div>

      <div className="cluster-rule-stack">
        <Collapse
          key={preview.previewId}
          destroyOnHidden
          defaultActiveKey={impacts.filter(group => group.impact !== 'RETAIN' && preview.counts[group.count] > 0).map(group => group.impact)}
          items={impacts.map(({ impact, count, tone, prefix }) => {
            const total = preview.counts[count];
            return {
              key: impact,
              label: (
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, width: '100%' }}>
                  <span style={{ fontWeight: 600 }}>{t(`ruleCluster.impact.${impact}`)}</span>
                  <Tag color={total > 0 ? tone : undefined} style={{ marginInlineEnd: 0, fontVariantNumeric: 'tabular-nums', fontWeight: 600 }}>
                    {total > 0 ? `${prefix}${total}` : total}
                  </Tag>
                </div>
              ),
              children: total > 0
                ? <ImpactHosts previewId={preview.previewId} impact={impact} />
                : <Typography.Text type="secondary">{t('classification.noHosts')}</Typography.Text>,
            };
          })}
        />

        <section className="cluster-rule-section-card">
          <div className="cluster-rule-section-head">
            <Space size={8}>
              <span className="cluster-rule-section-title">{t('ruleCluster.taskReferences')}</span>
              <HelpTip title={t('ruleCluster.taskImpact')} />
            </Space>
          </div>
          <div className="cluster-rule-section-body">
            {preview.taskReferences.items.length > 0 && (
              <ul className="cluster-rule-reference-list">
                {preview.taskReferences.items.map((item, index) => (
                  <li key={`${item.type ?? ''}:${item.id}:${index}`} className="cluster-rule-reference-item">
                    <span>{item.name || item.id}</span>
                  </li>
                ))}
              </ul>
            )}
            {(!preview.taskReferences.complete || preview.taskReferences.items.length === 0) && (
              <Typography.Text type="secondary">
                {!preview.taskReferences.complete ? t('ruleCluster.referencesIncomplete') : t('ruleCluster.referencesEmpty')}
              </Typography.Text>
            )}
          </div>
        </section>

        <div className="cluster-rule-action-bar">
          <Button icon={<RollbackOutlined aria-hidden />} disabled={publishing || uncertain} onClick={onBack}>
            {t('ruleCluster.backToDraft')}
          </Button>
          <Space wrap>
            <Button
              type="primary"
              icon={<CheckCircleOutlined aria-hidden />}
              loading={publishing}
              disabled={disabled}
              aria-label={publishLabel}
              onClick={onPublish}
            >
              {publishLabel}
            </Button>
          </Space>
        </div>
      </div>
    </div>
  </div>;
}
