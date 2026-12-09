import { Input, Select, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { ClusterCustomField, ClusterFieldValue } from '../../types';

type EditableField = Pick<ClusterCustomField, 'label' | 'type' | 'options' | 'required'> & { id: number | string };

interface Props {
  fields: EditableField[];
  values: Record<string, ClusterFieldValue>;
  onChange: (values: Record<string, ClusterFieldValue>) => void;
  disabled?: boolean;
}

/** One shared value form: a batch add applies these values to every newly selected host. */
export default function ClusterCustomFieldInputs({ fields, values, onChange, disabled }: Props) {
  const { t } = useTranslation();
  if (!fields.length) return null;
  const set = (field: EditableField, value: ClusterFieldValue) => {
    onChange({ ...values, [String(field.id)]: value });
  };
  return <div className="cluster-custom-field-inputs">
    {fields.map(field => {
      const key = String(field.id);
      const value = values[key];
      return <div key={key} className="cluster-custom-field-input-row">
        <Typography.Text strong>
          {field.label}
          {field.required ? <span className="cluster-custom-field-required" aria-hidden="true"> *</span> : null}
        </Typography.Text>
        {field.type === 'text' && <Input
          aria-label={field.label}
          value={typeof value === 'string' ? value : ''}
          disabled={disabled}
          maxLength={2000}
          onChange={event => set(field, event.target.value)}
          placeholder={t('cluster.customFields.valuePlaceholder')}
        />}
        {field.type === 'single_select' && <Select
          aria-label={field.label}
          value={typeof value === 'string' && value ? value : undefined}
          disabled={disabled}
          allowClear
          options={field.options.map(option => ({ value: option, label: option }))}
          onChange={next => set(field, next ?? null)}
          placeholder={t('cluster.customFields.selectPlaceholder')}
        />}
        {field.type === 'multi_select' && <Select
          aria-label={field.label}
          mode="multiple"
          value={Array.isArray(value) ? value : []}
          disabled={disabled}
          options={field.options.map(option => ({ value: option, label: option }))}
          onChange={next => set(field, next)}
          placeholder={t('cluster.customFields.selectPlaceholder')}
        />}
      </div>;
    })}
  </div>;
}
