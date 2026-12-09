import { Button, Select, Tooltip } from 'antd';
import { DeleteOutlined, PlusOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { TagVO } from '../../types';
import type { RuleCondition, RuleConditionType, RuleGroup } from '../../types/clusterRules';
import RuleShellFields from './RuleShellFields';

const conditionTypes: RuleConditionType[] = [
  'TAG', 'UBUNTU', 'MYSQL_SYSTEM_PACKAGE', 'MYSQL_SYSTEMD_RUNNING', 'MYSQL_DOCKER_RUNNING', 'SHELL',
];
const maxGroupDepth = 4;
const maxNodes = 40;

function countNodes(rule: RuleGroup): number {
  return 1 + rule.conditions.reduce((count, node) => count + ('operator' in node ? countNodes(node) : 1), 0);
}

export default function RuleConditionFields({ rule, tags, disabled, onChange, depth = 1, size = countNodes(rule) }: {
  rule: RuleGroup;
  tags: TagVO[];
  disabled: boolean;
  onChange: (group: RuleGroup) => void;
  depth?: number;
  size?: number;
}) {
  const { t } = useTranslation();
  const update = (index: number, node: RuleGroup | RuleCondition) => {
    onChange({ ...rule, conditions: rule.conditions.map((item, i) => i === index ? node : item) });
  };
  const add = (node: RuleGroup | RuleCondition) => {
    onChange({ ...rule, conditions: [...rule.conditions, node] });
  };
  const remove = (index: number) => {
    onChange({ ...rule, conditions: rule.conditions.filter((_, i) => index !== i) });
  };

  return <fieldset className={`cluster-rule-fieldset${depth > 1 ? ' cluster-rule-fieldset--nested' : ''}`} disabled={disabled}>
    <legend className={depth === 1 ? 'cluster-rule-root-legend' : undefined}>
      {t(depth === 1 ? 'ruleCluster.conditions' : 'ruleCluster.conditionGroup')}
    </legend>
    <div className="cluster-rule-group-header">
      <label className="cluster-rule-label cluster-match-selector">
        <span>{t('clusterCustomRule.matchMode')}</span>
        <Select aria-label={t('clusterCustomRule.matchMode')} value={rule.operator} disabled={disabled}
          onChange={operator => onChange({ ...rule, operator })}
          options={(['ALL', 'ANY'] as const).map(value => ({ value, label: t(`ruleCluster.operator.${value}`) }))} />
      </label>
    </div>

    <div className="cluster-rule-conditions-rail">
      {rule.conditions.length === 0 && (
        <div className="cluster-rule-empty-box">
          {t('clusterCustomRule.templatePlaceholder')}
        </div>
      )}
      {rule.conditions.map((node, index) => {
        if ('operator' in node) {
          return <div key={index} className="cluster-rule-condition-group-row">
            <RuleConditionFields rule={node} tags={tags} disabled={disabled} depth={depth + 1} size={size}
              onChange={updated => update(index, updated)} />
            <Tooltip title={t('cluster.remove')}>
              <Button type="text" danger icon={<DeleteOutlined aria-hidden />} disabled={disabled}
                aria-label={t('ruleCluster.removeCondition', { number: index + 1 })}
                onClick={() => remove(index)} />
            </Tooltip>
          </div>;
        }
        const isTag = node.type === 'TAG';
        return <div key={index} className="cluster-rule-condition">
          <div className={`cluster-rule-condition-top${isTag ? ' cluster-rule-condition-top--split' : ''}`}>
            <span className="cluster-rule-condition-index" aria-hidden>#{index + 1}</span>
            <label className="cluster-rule-label">
              <span>{t('ruleCluster.conditionNumber', { number: index + 1 })}</span>
              <Select<RuleConditionType> value={node.type} disabled={disabled}
                aria-label={t('ruleCluster.conditionNumber', { number: index + 1 })}
                onChange={type => update(index, { type })}
                options={conditionTypes.map(type => ({
                  value: type, label: t(type === 'SHELL' ? 'clusterCustomRule.shell' : `ruleCluster.condition.${type}`),
                }))} />
            </label>
            {isTag && <label className="cluster-rule-label">
              <span>{t('ruleCluster.condition.TAG')}</span>
              <Select<number> value={node.tagId} placeholder={t('cluster.customFields.selectPlaceholder')} disabled={disabled}
                aria-label={t('ruleCluster.condition.TAG')} showSearch={{ optionFilterProp: 'label' }}
                onChange={tagId => update(index, { type: 'TAG', tagId })}
                options={[
                  ...(node.tagId && !tags.some(tag => tag.id === node.tagId)
                    ? [{ label: t('ruleCluster.tagId', { id: node.tagId }), value: node.tagId, disabled: true }] : []),
                  ...tags.map(tag => ({ label: tag.name, value: tag.id })),
                ]} />
            </label>}
            <Tooltip title={t('cluster.remove')}>
              <Button type="text" danger icon={<DeleteOutlined aria-hidden />} disabled={disabled}
                aria-label={t('ruleCluster.removeCondition', { number: index + 1 })}
                onClick={() => remove(index)} />
            </Tooltip>
          </div>
          {node.type === 'SHELL' && <RuleShellFields key={node.shell?.scriptName ?? 'inline'}
            shell={node.shell} disabled={disabled} onChange={shell => update(index, { type: 'SHELL', shell })} />}
        </div>;
      })}
    </div>

    <div className="cluster-rule-add-bar">
      <Select<RuleConditionType> className="cluster-rule-add-select" value={undefined}
        disabled={disabled || size >= maxNodes} onSelect={type => add({ type })}
        aria-label={t('ruleCluster.addCondition')} placeholder={`+ ${t('ruleCluster.addCondition')}`}
        options={conditionTypes.map(type => ({
          value: type, label: t(type === 'SHELL' ? 'clusterCustomRule.shell' : `ruleCluster.condition.${type}`),
        }))} />
      {depth < maxGroupDepth && (
        <Button icon={<PlusOutlined aria-hidden />} disabled={disabled || size + 1 > maxNodes}
          onClick={() => add({ operator: 'ALL', conditions: [] })}>
          {t('ruleCluster.addGroup')}
        </Button>
      )}
    </div>
  </fieldset>;
}
