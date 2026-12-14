import type { FormItemProps } from 'antd';
import { Form } from 'antd';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';

export default function OpsFormField({ label, hint, fieldId, ...item }: FormItemProps & {
  label: string; hint?: string; fieldId?: string; name: string;
}) {
  const { t } = useTranslation();
  const required = item.required ?? item.rules?.some(rule => typeof rule !== 'function' && rule.required);
  return <div className="ops-form-field">
    <div className="ops-form-label">
      <label htmlFor={fieldId ?? item.name}>{required && <span aria-hidden="true">*</span>}{label}</label>
      {hint && <HelpTip interactive title={hint} ariaLabel={t('aiOps.fieldHelp', { field: label })} />}
    </div>
    <Form.Item {...item} messageVariables={{ label }} />
  </div>;
}
