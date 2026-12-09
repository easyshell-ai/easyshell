import { Tag } from 'antd';
import {
  AppstoreOutlined,
  ClusterOutlined,
  CodeOutlined,
  DatabaseOutlined,
  DesktopOutlined,
  TagOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { TagVO } from '../../types';
import type { RuleBatch, RuleConditionType, RuleGroup, RuleStatus } from '../../types/clusterRules';
import { conditionLabel } from './rulePresentation';

function ConditionIcon({ type }: { type: RuleConditionType }) {
  if (type === 'SHELL') return <CodeOutlined className="cluster-logic-leaf-icon" />;
  if (type === 'TAG') return <TagOutlined className="cluster-logic-leaf-icon" />;
  if (type === 'UBUNTU') return <DesktopOutlined className="cluster-logic-leaf-icon" />;
  if (type === 'MYSQL_DOCKER_RUNNING') return <AppstoreOutlined className="cluster-logic-leaf-icon" />;
  return <DatabaseOutlined className="cluster-logic-leaf-icon" />;
}

export function RuleConditions({ rule, tags, nested = false }: {
  rule: RuleGroup;
  tags: TagVO[];
  nested?: boolean;
}) {
  const { t } = useTranslation();
  return <div className={`cluster-logic-tree${nested ? ' cluster-logic-tree--nested' : ''}`}>
    <span className={`cluster-logic-operator cluster-logic-operator--${rule.operator}`}>
      {t(`ruleCluster.operator.${rule.operator}`)}
    </span>
    {!!rule.conditions.length && <ul className="cluster-logic-list">
      {rule.conditions.map((condition, index) => (
        <li key={index}>
          {'operator' in condition
            ? <RuleConditions rule={condition} tags={tags} nested />
            : <div className="cluster-logic-leaf">
              <div className="cluster-logic-leaf-head">
                <ConditionIcon type={condition.type} />
                <span>{conditionLabel(t, condition, tags)}</span>
              </div>
              {condition.type === 'SHELL' && condition.shell?.script.trim() && (
                <pre className="cluster-logic-shell-snippet">{condition.shell.script.trim()}</pre>
              )}
            </div>}
        </li>
      ))}
    </ul>}
  </div>;
}

export function RuleTypeBadge({ rule }: { rule: boolean }) {
  const { t } = useTranslation();
  return <Tag
    icon={rule ? <ThunderboltOutlined /> : <ClusterOutlined />}
    color={rule ? 'blue' : undefined}
    style={{ marginInlineEnd: 0 }}
  >
    {t(rule ? 'ruleCluster.type.RULE' : 'ruleCluster.type.MANUAL')}
  </Tag>;
}

export function RuleStatusBadge({ status }: { status: RuleStatus }) {
  const { t } = useTranslation();
  const color = status === 'ENABLED' ? 'success' : status === 'NEEDS_ATTENTION' ? 'warning' : 'default';
  return <Tag color={color} style={{ marginInlineEnd: 0 }}>{t(`ruleCluster.status.${status}`)}</Tag>;
}

export function BatchStatusBadge({ batch }: { batch: RuleBatch }) {
  const { t } = useTranslation();
  const review = batch.status === 'APPLIED' && (batch.counts?.unknown ?? 0) > 0;
  const color = review
    ? 'warning'
    : batch.status === 'APPLIED'
      ? 'success'
      : batch.status === 'FAILED'
        ? 'error'
        : 'processing';
  return <Tag color={color} style={{ marginInlineEnd: 0 }}>
    {t(review ? 'ruleCluster.batch.review' : `ruleCluster.batch.${batch.status}`)}
  </Tag>;
}
