import { Button, Dropdown, Input, InputNumber, Select, Tooltip } from 'antd';
import type { MenuProps } from 'antd';
import { DeleteOutlined, PlusOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { TagVO } from '../../types';
import type { NumericFactType, RuleCondition, RuleConditionType, RuleGroup } from '../../types/clusterRules';
import HelpTip from '../../components/common/HelpTip';
import { conditionTypeLabel, numericComparisons, systemConditionTypes } from './rulePresentation';
import RuleShellFields from './RuleShellFields';

const maxGroupDepth = 4;
const maxNodes = 40;

function countNodes(rule: RuleGroup): number {
  return 1 + rule.conditions.reduce((count, node) => count + ('operator' in node ? countNodes(node) : 1), 0);
}

function CapacityFields({ node, disabled, onChange }: {
  node: Extract<RuleCondition, { type: NumericFactType }>;
  disabled: boolean;
  onChange: (condition: RuleCondition) => void;
}) {
  const { t } = useTranslation();
  const comparison = node.fact?.comparison ?? 'AT_LEAST';
  const cores = node.type === 'CPU_CORES';
  const amountLabel = cores ? t('ruleConditions.coreCount') : t('ruleConditions.sizeGiB');
  return <div className="cluster-shell-comparison">
    <label className="cluster-rule-label">
      <span>{t('ruleConditions.comparison')}</span>
      <Select aria-label={t('ruleConditions.comparison')} value={comparison} disabled={disabled} virtual={false}
        options={numericComparisons.map(value => ({ value, label: t(`ruleConditions.${value}`) }))}
        onChange={value => onChange({ type: node.type, fact: { comparison: value, amount: node.fact?.amount } })} />
    </label>
    <label className="cluster-rule-label">
      <span className="cluster-rule-label-head">
        <span>{amountLabel}</span>
        {node.type === 'DISK_TOTAL' && <HelpTip title={t('ruleConditions.diskHelp')} />}
      </span>
      <InputNumber aria-label={amountLabel} min={cores ? 1 : 0.001} max={cores ? 1_048_576 : 8_589_934_591}
        precision={cores ? 0 : 3} disabled={disabled} value={node.fact?.amount}
        onChange={amount => onChange({ type: node.type, fact: { comparison, amount: amount ?? undefined } })} />
    </label>
  </div>;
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
  const offer = (type: RuleConditionType) => ({ value: type, label: conditionTypeLabel(t, type) });
  const choices = [
    { label: t('ruleConditions.systemGroup'), options: systemConditionTypes.map(offer) },
    { label: t('ruleConditions.shellGroup'), options: [offer('SHELL')] },
  ];
  const update = (index: number, node: RuleGroup | RuleCondition) => {
    onChange({ ...rule, conditions: rule.conditions.map((item, i) => i === index ? node : item) });
  };
  const add = (node: RuleGroup | RuleCondition) => {
    onChange({ ...rule, conditions: [...rule.conditions, node] });
  };
  const remove = (index: number) => {
    onChange({ ...rule, conditions: rule.conditions.filter((_, i) => index !== i) });
  };
  const addConditionItems: MenuProps['items'] = choices.map(({ label, options }) => ({
    type: 'group',
    label,
    children: options.map(({ value, label: conditionLabel }) => ({
      key: value, label: conditionLabel, onClick: () => add({ type: value }),
    })),
  }));
  const cannotAddCondition = disabled || size >= maxNodes;

  return <fieldset className={`cluster-rule-fieldset${depth > 1 ? ' cluster-rule-fieldset--nested' : ''}`} disabled={disabled}>
    <legend className={depth === 1 ? 'cluster-rule-root-legend' : undefined}>
      {t(depth === 1 ? 'ruleCluster.conditions' : 'ruleCluster.conditionGroup')}
    </legend>
    {(rule.conditions.length > 1 || rule.operator === 'ANY') && <div className="cluster-rule-group-header">
      <label className="cluster-rule-label cluster-match-selector">
        <span>{t('clusterCustomRule.matchMode')}</span>
        <Select aria-label={t('clusterCustomRule.matchMode')} value={rule.operator} disabled={disabled}
          onChange={operator => onChange({ ...rule, operator })}
          options={(['ALL', 'ANY'] as const).map(value => ({ value, label: t(`ruleCluster.operator.${value}`) }))} />
      </label>
    </div>}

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
         const legacyShell = node.type === 'SHELL' && node.shell && node.shell.comparison !== 'CONTAINS';
        return <div key={index} className="cluster-rule-condition">
          <div className={`cluster-rule-condition-top${isTag ? ' cluster-rule-condition-top--split' : ''}`}>
            <span className="cluster-rule-condition-index" aria-hidden>#{index + 1}</span>
            <label className="cluster-rule-label">
              <span>{t('ruleCluster.conditionNumber', { number: index + 1 })}</span>
               <Select<RuleConditionType> value={node.type} disabled={disabled} virtual={false}
                 aria-label={t('ruleCluster.conditionNumber', { number: index + 1 })}
                 onChange={type => update(index, { type })}
                 labelRender={option => legacyShell ? t('ruleConditions.shellGroup') : option.label}
                 options={node.type === 'SHELL' || systemConditionTypes.some(type => type === node.type)
                   ? choices : [offer(node.type), ...choices]} />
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
           {(node.type === 'OPERATING_SYSTEM' || node.type === 'SOFTWARE_TAG') && <label className="cluster-rule-label">
             <span className="cluster-rule-label-head">
               <span>{t('ruleConditions.containsText')}</span>
               {node.type === 'SOFTWARE_TAG' && <HelpTip title={t('ruleConditions.tagHelp')} />}
             </span>
             <Input aria-label={t('ruleConditions.containsText')} disabled={disabled} maxLength={64} value={node.fact?.text ?? ''}
               onChange={event => update(index, { type: node.type, fact: { text: event.target.value } })} />
           </label>}
           {(node.type === 'CPU_CORES' || node.type === 'RAM_TOTAL' || node.type === 'DISK_TOTAL') && (
             <CapacityFields node={node} disabled={disabled} onChange={updated => update(index, updated)} />
           )}
           {node.type === 'SHELL' && <RuleShellFields key={node.shell?.scriptName ?? 'inline'}
            shell={node.shell} disabled={disabled} onChange={shell => update(index, { type: 'SHELL', shell })} />}
        </div>;
      })}
    </div>

    <div className="cluster-rule-add-bar">
      <Dropdown trigger={['click']} autoFocus disabled={cannotAddCondition}
        menu={{ items: addConditionItems, selectable: false }}>
        <Button icon={<PlusOutlined aria-hidden />} aria-haspopup="menu" disabled={cannotAddCondition}>
          {t('ruleCluster.addCondition')}
        </Button>
      </Dropdown>
      {depth < maxGroupDepth && (
        <Button icon={<PlusOutlined aria-hidden />} disabled={disabled || size + 1 > maxNodes}
          onClick={() => add({ operator: 'ALL', conditions: [] })}>
          {t('ruleCluster.addGroup')}
        </Button>
      )}
    </div>
  </fieldset>;
}
