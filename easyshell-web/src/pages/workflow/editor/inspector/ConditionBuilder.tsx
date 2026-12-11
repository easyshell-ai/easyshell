import React, { useMemo, useState } from 'react';
import { Alert, Input, Select, Space, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { WorkflowVariableGroup } from '../../variables';
import { VariableInput } from './VariablePicker';
import {
  CONDITION_OPERATORS,
  composeCondition,
  isAdvancedCondition,
  parseCondition,
  type ConditionOperator,
  type ConditionParts,
} from './conditionBuilderModel';

/**
 * Edit a condition with a left operand, operator, and a literal or variable on
 * the right, or enter an expression directly in the advanced textarea.
 *
 * The raw expression is authoritative. Structured controls only compose and
 * write it back. Preserve compound or unparseable expressions in the textarea
 * and prompt the user to use advanced mode.
 */
export interface ConditionBuilderProps {
  value?: string;
  onChange?: (value: string) => void;
  groups: WorkflowVariableGroup[];
  /** ID injected by Ant Design Form.Item for the label's htmlFor attribute. */
  id?: string;
}

const EMPTY_PARTS: ConditionParts = { left: '', operator: '==', right: '' };

export const ConditionBuilder: React.FC<ConditionBuilderProps> = ({ value = '', onChange, groups, id }) => {
  const { t } = useTranslation();
  const parsedValue = useMemo(() => parseCondition(value), [value]);
  // Keep the structured edit while it still matches the composed value. An external value change takes precedence.
  const [editing, setEditing] = useState<{ base: string; parts: ConditionParts } | null>(null);
  const parts = editing && editing.base === value ? editing.parts : parsedValue ?? EMPTY_PARTS;
  const advanced = isAdvancedCondition(value);

  const update = (next: Partial<ConditionParts>) => {
    const merged = { ...parts, ...next };
    const expression = composeCondition(merged);
    // Do not replace the raw expression until both operands are set, so starting an edit cannot clear it.
    if (expression) {
      setEditing({ base: expression, parts: merged });
      onChange?.(expression);
    } else {
      setEditing({ base: value, parts: merged });
    }
  };

  return (
    <div className="wf-condition-builder" data-testid="condition-builder">
      <Typography.Text type="secondary" className="wf-condition-builder-hint">
        {t('workflow.condition.builderHint')}
      </Typography.Text>
      <Space direction="vertical" size={6} style={{ width: '100%' }}>
        <div className="wf-condition-row">
          <span className="wf-condition-label">{t('workflow.condition.left')}</span>
          <VariableInput
            groups={groups}
            mode="expression"
            value={parts.left}
            onChange={(left) => update({ left })}
            ariaLabel={t('workflow.condition.left')}
            placeholder="nodes.n1.output.count"
            monospace
          />
        </div>
        <div className="wf-condition-row">
          <span className="wf-condition-label">{t('workflow.condition.operator')}</span>
          <Select
            value={parts.operator}
            onChange={(operator: ConditionOperator) => update({ operator })}
            options={CONDITION_OPERATORS.map((operator) => ({ value: operator, label: operator }))}
            style={{ width: 120 }}
            aria-label={t('workflow.condition.operator')}
          />
        </div>
        <div className="wf-condition-row">
          <span className="wf-condition-label">{t('workflow.condition.right')}</span>
          <VariableInput
            groups={groups}
            mode="expression"
            value={parts.right}
            onChange={(right) => update({ right })}
            ariaLabel={t('workflow.condition.right')}
            placeholder={t('workflow.condition.rightPlaceholder')}
            monospace
          />
        </div>
      </Space>

      <div className="wf-condition-advanced" data-testid="condition-advanced">
        <span className="wf-condition-label">{t('workflow.condition.advanced')}</span>
        <Input.TextArea
          id={id}
          value={value}
          onChange={(event) => onChange?.(event.target.value)}
          rows={3}
          placeholder="nodes.n1.output.count > 0"
          style={{ fontFamily: 'monospace', fontSize: 12 }}
          aria-label={t('workflow.form.expression')}
          data-testid="condition-raw"
        />
        <Typography.Text type="secondary" className="wf-condition-builder-hint">
          {t('workflow.condition.advancedHint')}
        </Typography.Text>
      </div>

      {advanced && (
        <Alert
          type="warning"
          showIcon
          message={t('workflow.condition.advancedOnly')}
          description={t('workflow.condition.advancedOnlyDesc')}
        />
      )}
    </div>
  );
};

export default ConditionBuilder;
